package org.siloserver.silo.android.ui.navigation

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInput
import kotlinx.coroutines.flow.first

/**
 * Feed the pull into the same predictive Back host as an edge gesture. This
 * keeps the actual source page underneath, including its current scroll position.
 * The detail surface itself follows the finger and settles before completion.
 */
internal class DetailPullNavigation(private val nav: NavHostController) : NavigationEventInput() {
    private var pulling: NavBackStackEntry? = null

    var completed by mutableStateOf<NavBackStackEntry?>(null)
        private set

    fun owns(entry: NavBackStackEntry) = pulling === entry || completed === entry

    fun progress(entry: NavBackStackEntry, fraction: Float) {
        if (fraction <= 0f || nav.currentBackStackEntry !== entry) {
            if (pulling === entry) cancel()
            return
        }
        if (pulling == null && nav.previousBackStackEntry != null) {
            pulling = entry
            dispatchOnBackStarted(NavigationEvent())
        }
        if (pulling === entry) dispatchOnBackProgressed(NavigationEvent(progress = fraction))
    }

    fun finish(entry: NavBackStackEntry): Boolean {
        if (pulling !== entry) return false
        if (nav.currentBackStackEntry !== entry || nav.previousBackStackEntry == null) {
            cancel()
            return false
        }
        // NavHost can recompose the outgoing entry after previousBackStackEntry
        // becomes null and the page loses its drag modifier.
        completed = entry
        pulling = null
        dispatchOnBackCompleted()
        return true
    }

    suspend fun clearAfterPop(entry: NavBackStackEntry) {
        // Predictive Back holds the entry at STARTED. A pop destroys it after
        // the transition. If Back was interrupted, show it again on resume.
        entry.lifecycle.currentStateFlow.first {
            it == Lifecycle.State.DESTROYED || it == Lifecycle.State.RESUMED
        }
        if (completed === entry) completed = null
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
    input.completed?.let { entry ->
        LaunchedEffect(input, entry) { input.clearAfterPop(entry) }
    }
    DisposableEffect(dispatcher, input) {
        dispatcher.addInput(input)
        onDispose {
            input.cancel()
            dispatcher.removeInput(input)
        }
    }
    return input
}

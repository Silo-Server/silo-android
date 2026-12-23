package org.siloserver.silo.android.ui.navigation

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.NavHostController
import androidx.navigationevent.NavigationEvent
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.NavigationEventInput
import kotlinx.coroutines.flow.first
import org.siloserver.silo.android.ui.components.pullDownToDismiss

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

    fun canStart(entry: NavBackStackEntry) =
        nav.currentBackStackEntry === entry && nav.previousBackStackEntry != null &&
            entry.lifecycle.currentState == Lifecycle.State.RESUMED && pulling == null && completed == null

    fun setPulling(entry: NavBackStackEntry, active: Boolean) {
        if (!active) {
            if (pulling === entry) cancel()
        } else if (canStart(entry)) {
            pulling = entry
            dispatchOnBackStarted(NavigationEvent())
            // One seek brings the previous page into composition. The graphics layer
            // tracks the finger without asking NavHost to seek on every frame.
            dispatchOnBackProgressed(NavigationEvent(progress = 0.01f))
        }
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

private class DetailPageState(val isPulling: () -> Boolean) {
    var feed: ScrollableState? = null
}

private val LocalDetailPage = staticCompositionLocalOf<DetailPageState?> { null }

/** Time for a whole page width. Letting go part way takes only what is left of it. */
private const val BackSwipeDurationMs = 300

/** Linear, because the gesture seeks through it: any easing would pull the page away from the finger. */
internal fun slideOutWithBackSwipe(swipeEdge: Int): ExitTransition =
    slideOutHorizontally(tween(BackSwipeDurationMs, easing = LinearEasing)) { width ->
        if (swipeEdge == NavigationEvent.EDGE_RIGHT) -width else width
    }

/** Whether [slideOutWithBackSwipe] moves the page to the start edge, where the sidebar is. */
internal fun slidesTowardStart(swipeEdge: Int, layoutDirection: LayoutDirection): Boolean =
    (swipeEdge == NavigationEvent.EDGE_RIGHT) == (layoutDirection == LayoutDirection.Ltr)

/** Keep the gesture outside the moving surface, including the header and loading states. */
internal fun NavGraphBuilder.detailPage(
    input: DetailPullNavigation?,
    route: String,
    arguments: List<NamedNavArgument> = emptyList(),
    /** Set for a page that also opens inside a tab, where it keeps the tab bar (see [tabPage]). */
    insideTabs: NavHostController? = null,
    content: @Composable AnimatedContentScope.(NavBackStackEntry) -> Unit,
) {
    composable(route, arguments) { entry ->
        if (input?.completed === entry) return@composable
        val destination = this
        val page = remember(input, entry) { DetailPageState { input?.owns(entry) == true } }
        CompositionLocalProvider(LocalDetailPage provides page) {
            val fill = Modifier.fillMaxSize()
            val modifier = if (input == null) fill else fill.pullDownToDismiss(
                atTop = { page.feed?.canScrollBackward != true && input.canStart(entry) },
                onPullingChanged = { input.setPulling(entry, it) },
                onDismiss = { input.finish(entry) },
            )
            if (insideTabs == null) {
                Box(modifier) { destination.content(entry) }
            } else {
                PageInTab(insideTabs, entry, modifier) { destination.content(entry) }
            }
        }
    }
}

// Only the main vertical feed participates. Read its current position on touch
// down, independently of the header's asynchronously updated parallax offset.
@Composable
internal fun rememberDetailListState(): LazyListState = rememberLazyListState().also { BindDetailFeed(it) }

@Composable
internal fun rememberDetailGridState(): LazyGridState = rememberLazyGridState().also { BindDetailFeed(it) }

@Composable
private fun BindDetailFeed(feed: ScrollableState) {
    val page = LocalDetailPage.current ?: return
    DisposableEffect(page, feed) {
        page.feed = feed
        onDispose { if (page.feed === feed) page.feed = null }
    }
}

/** Predictive Back pauses the entry even when the viewer stays on the page.
 * Do not reload or clear track choices on that pause/resume pair. */
@Composable
internal fun DetailLifecycleEffect(onResume: () -> Unit, onPause: () -> Unit = {}) {
    val owner = LocalLifecycleOwner.current
    val page = LocalDetailPage.current
    val resume by rememberUpdatedState(onResume)
    val pause by rememberUpdatedState(onPause)
    DisposableEffect(owner, page) {
        var deferredPause = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    deferredPause = page?.isPulling() == true
                    if (!deferredPause) pause()
                }
                Lifecycle.Event.ON_STOP -> {
                    if (deferredPause) pause()
                    deferredPause = false
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (!deferredPause) resume()
                    deferredPause = false
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            if (deferredPause) pause()
        }
    }
}

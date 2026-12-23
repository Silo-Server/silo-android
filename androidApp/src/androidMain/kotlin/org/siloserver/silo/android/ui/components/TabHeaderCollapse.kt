package org.siloserver.silo.android.ui.components

import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * How far a tab's header has slid away, as iOS's
 * `toolbarMinimizationBehavior(.onScrollDown)`: scrolling down takes the header
 * with the content, scrolling back up brings it back from anywhere on the page,
 * and letting go part way settles it on the nearer side. The tab bar keeps its
 * own rule: only the top of the page expands it.
 */
@Stable
class TabHeaderCollapse internal constructor(
    /** Scroll distance that takes the header all the way out, in pixels. */
    private val distance: Float,
    private val scope: CoroutineScope?,
    private val staysOpen: () -> Boolean,
) {
    /** 0 while the header is in place, 1 once it is gone. Read it while laying out or drawing. */
    var progress by mutableFloatStateOf(0f)
        private set

    /** Something else on the page still has to scroll away first, such as Calendar's large title. */
    internal var waitsForPage: () -> Boolean = { false }

    private var settling: Job? = null

    /** The content moved by [delta] pixels; positive is toward the end of the page. */
    internal fun onContentScrolled(delta: Float) {
        if (delta == 0f || delta.isNaN()) return
        settling?.cancel()
        if (delta > 0f && progress == 0f && (staysOpen() || waitsForPage())) return
        progress = (progress + delta / distance).coerceIn(0f, 1f)
    }

    internal fun settle() = animateTo(if (progress < 0.5f) 0f else 1f)

    internal fun expand() = animateTo(0f)

    private fun animateTo(target: Float) {
        settling?.cancel()
        if (progress == target) return
        settling = scope?.launch {
            animate(progress, target, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { value, _ ->
                progress = value.coerceIn(0f, 1f)
            }
        }
    }
}

/** The header of the tab on screen. Outside the tab shell it never moves. */
internal val LocalTabHeaderCollapse = staticCompositionLocalOf {
    TabHeaderCollapse(distance = 1f, scope = null, staysOpen = { true })
}

/** [pinned] keeps the header in place. So does TalkBack, which could not reach a hidden one. */
@Composable
internal fun rememberTabHeaderCollapse(pinned: Boolean): TabHeaderCollapse {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val distance = with(LocalDensity.current) { TabContentTop.toPx() }
    val isPinned by rememberUpdatedState(pinned)
    return remember(context, scope, distance) {
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        TabHeaderCollapse(distance, scope) { isPinned || accessibility.isTouchExplorationEnabled }
    }
}

/** How far the header, and anything pinned under it, has moved up. */
internal fun Density.tabHeaderTravelPx(collapse: TabHeaderCollapse): Int =
    ((TopBarRowTopInset + TabHeaderRowHeight).toPx() * collapse.progress).roundToInt()

/** Slides a header row out through the status bar, fading and blurring. Once gone, it takes no touches. */
internal fun Modifier.slidesAwayWith(collapse: TabHeaderCollapse): Modifier = layout { measurable, constraints ->
    val row = measurable.measure(constraints)
    layout(row.width, row.height) {
        val progress = collapse.progress
        if (progress == 1f) return@layout
        row.placeWithLayer(0, -tabHeaderTravelPx(collapse)) {
            alpha = 1f - progress
            renderEffect = if (progress > 0f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val radius = HeaderExitBlur.toPx() * progress
                BlurEffect(radius, radius, TileMode.Decal)
            } else {
                null
            }
        }
    }
}

/**
 * The glass behind a tab header, faded in by [alpha]. It shortens with the
 * header, and what is left keeps the status bar readable.
 */
@Composable
internal fun BoxScope.TabHeaderGlass(glass: HazeState, collapse: TabHeaderCollapse, alpha: () -> Float) {
    Box(
        Modifier
            .matchParentSize()
            .layout { measurable, constraints ->
                val height = (constraints.maxHeight - tabHeaderTravelPx(collapse)).coerceAtLeast(0)
                val placeable = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
                layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, 0) }
            }
            .graphicsLayer { this.alpha = alpha() }
            .topBarGlass(glass, progressive = true),
    )
}

private val HeaderExitBlur = 8.dp

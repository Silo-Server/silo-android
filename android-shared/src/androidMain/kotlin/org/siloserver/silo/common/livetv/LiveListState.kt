package org.siloserver.silo.common.livetv

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.siloserver.silo.livetv.ListMove

/**
 * Keeps a screen on the viewer's rows when the list they come from puts them
 * at another place: [goTo] when another list was opened, [glide] when the one
 * on screen starts over, [moveBy] when rows appeared or left above. It runs
 * before the new rows are laid out, so nothing on screen is seen to jump. Its
 * place survives leaving the screen, and the system ending the app: the new
 * list then counts from the start again, behind what was saved, and the screen
 * stays where it was restored.
 */
@Composable
fun FollowList(move: ListMove?, goTo: (row: Int) -> Unit, glide: () -> Unit = { goTo(0) }, moveBy: (rows: Int) -> Unit) {
    var opened by rememberSaveable { mutableIntStateOf(0) }
    var by by rememberSaveable { mutableIntStateOf(0) }
    if (move == null || (move.opened == opened && move.by == by)) return
    SideEffect {
        when {
            move.opened > opened -> if (move.glide) glide() else goTo(move.by)
            move.opened == opened -> moveBy(move.by - by)
        }
        opened = move.opened
        by = move.by
    }
}

@Composable
fun FollowList(move: ListMove?, state: LazyListState, glide: () -> Unit = { state.requestScrollToItem(0) }) = FollowList(
    move, { state.requestScrollToItem(it) }, glide,
) { state.requestScrollToItem((state.firstVisibleItemIndex + it).coerceAtLeast(0), state.firstVisibleItemScrollOffset) }

@Composable
fun FollowList(move: ListMove?, state: LazyGridState) = FollowList(
    move, { state.requestScrollToItem(it) },
) { state.requestScrollToItem((state.firstVisibleItemIndex + it).coerceAtLeast(0), state.firstVisibleItemScrollOffset) }

/** How a guide that starts over moves, in rows and in time alike. Without animations on the device it jumps. */
val GuideGlide: TweenSpec<Float> = tween(500, easing = FastOutSlowInEasing)

/** From farther down, only this many rows are scrolled past, so a glide is as quick from anywhere. */
private const val GLIDE_ROWS = 12

/** Before [glideToTop], and before the first rows are laid out: rows farther down may be gone by then. */
fun LazyListState.prepareGlide() {
    if (firstVisibleItemIndex >= GLIDE_ROWS) requestScrollToItem(GLIDE_ROWS)
}

/** Scrolls to the first row. The rows are all as tall as each other. */
suspend fun LazyListState.glideToTop() {
    val rowPx = layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 0
    val distance = firstVisibleItemIndex.coerceAtMost(GLIDE_ROWS) * rowPx + firstVisibleItemScrollOffset
    if (distance > 0) animateScrollBy(-distance.toFloat(), GuideGlide)
    if (firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0) scrollToItem(0)
}

/** The rows on screen, first to last; null before the list is laid out. */
val LazyListState.rowsOnScreen: IntRange?
    get() = layoutInfo.visibleItemsInfo.let { rows -> if (rows.isEmpty()) null else rows.first().index..rows.last().index }

val LazyGridState.cardsOnScreen: IntRange?
    get() = layoutInfo.visibleItemsInfo.let { cards -> if (cards.isEmpty()) null else cards.first().index..cards.last().index }

/** Stands where text will be, in a row that is still being read. */
@Composable
fun LivePlaceholder(modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(5.dp)).background(Color.White.copy(alpha = .10f)))
}

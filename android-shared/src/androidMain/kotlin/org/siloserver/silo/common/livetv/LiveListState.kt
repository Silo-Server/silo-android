package org.siloserver.silo.common.livetv

import androidx.compose.foundation.background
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
 * at another place: [goTo] when another list was opened, [moveBy] when rows
 * appeared or left above. It runs before the new rows are laid out, so
 * nothing on screen is seen to jump. Its place survives leaving the screen,
 * and the system ending the app: the new list then counts from the start
 * again, behind what was saved, and the screen stays where it was restored.
 */
@Composable
fun FollowList(move: ListMove?, goTo: (row: Int) -> Unit, moveBy: (rows: Int) -> Unit) {
    var opened by rememberSaveable { mutableIntStateOf(0) }
    var by by rememberSaveable { mutableIntStateOf(0) }
    if (move == null || (move.opened == opened && move.by == by)) return
    SideEffect {
        when {
            move.opened > opened -> goTo(move.by)
            move.opened == opened -> moveBy(move.by - by)
        }
        opened = move.opened
        by = move.by
    }
}

@Composable
fun FollowList(move: ListMove?, state: LazyListState) = FollowList(
    move, { state.requestScrollToItem(it) },
    { state.requestScrollToItem((state.firstVisibleItemIndex + it).coerceAtLeast(0), state.firstVisibleItemScrollOffset) },
)

@Composable
fun FollowList(move: ListMove?, state: LazyGridState) = FollowList(
    move, { state.requestScrollToItem(it) },
    { state.requestScrollToItem((state.firstVisibleItemIndex + it).coerceAtLeast(0), state.firstVisibleItemScrollOffset) },
)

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

package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import kotlinx.coroutines.flow.collectLatest
import org.siloserver.silo.common.ui.plainLayer

/**
 * What a page of rows does once it has come to rest after a press.
 *
 * It gets the rows just above and below the screen placed and drawn, so the
 * next press only has to move them: placing and drawing a whole row takes
 * longer than the frame that would bring it in. Then the rows become one
 * picture, because the hero above them goes on fading for a while and every
 * frame of that draws the whole screen again.
 */
@Stable
internal class TvPageRest(
    private val page: LazyListState,
    private val turns: TvDrawTurns,
    private val spareTime: TvSpareTime,
) {
    private var card: TvCardFocus? = null
    private var hasFocus by mutableStateOf(false)
    private var isInView by mutableStateOf(true)
    private var isLifted by mutableStateOf(true)
    private var nextRowsReady by mutableStateOf(false)
    private val rows = mutableStateMapOf<Int, PinnableContainer>()
    private val kept = mutableMapOf<PinnableContainer, PinnableContainer.PinnedHandle>()

    private var remeasurement: Remeasurement? = null

    /** For the list of rows itself. */
    val list: Modifier = object : RemeasurementModifier {
        override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
            this@TvPageRest.remeasurement = remeasurement
        }
    }.onFocusChanged { onFocus(it.hasFocus) }

    private val hasArrived: Boolean get() = isInView && isLifted && !page.isScrollInProgress

    val isResting: Boolean get() = hasArrived && nextRowsReady

    /** [card] took focus, so it starts to lift and its row may start to scroll. */
    fun begin(card: TvCardFocus) {
        this.card = card
        isInView = false
        isLifted = false
        nextRowsReady = false
    }

    fun inView(card: TvCardFocus) {
        if (this.card === card) isInView = true
    }

    fun lifted(card: TvCardFocus) {
        if (this.card === card) isLifted = true
    }

    /**
     * Focus came to the page or went, such as to the menu bar. It comes back to
     * the placed row nearest the top. That has to be the row it left, so the
     * one above can't stay placed meanwhile.
     */
    private fun onFocus(hasFocus: Boolean) {
        this.hasFocus = hasFocus
        if (hasFocus) return
        kept.values.forEach { it.release() }
        kept.clear()
    }

    fun add(index: Int, row: PinnableContainer) {
        rows[index] = row
    }

    fun remove(index: Int, row: PinnableContainer) {
        if (rows[index] === row) rows.remove(index)
        kept.remove(row)?.release()
    }

    suspend fun prepareNextRows() {
        snapshotFlow { if (hasFocus && hasArrived) nextRows() else null }.collectLatest { next ->
            if (next == null) return@collectLatest
            // Moving on cuts this short, so moves in quick succession may have left rows behind.
            if ((kept.keys - next).size > MostRowsLeftBehind) release(kept.keys - next)
            val new = next - kept.keys
            if (new.isNotEmpty()) {
                nextRowsReady = false
                // Lazy lists place whatever is pinned, on screen or not.
                betweenFrames { if (hasFocus) new.forEach { if (rows.containsValue(it)) kept[it] = it.pin() } }
                turns.finish()
            }
            val old = kept.keys - next
            if (old.isNotEmpty()) release(old)
            nextRowsReady = true
        }
    }

    private suspend fun release(old: Set<PinnableContainer>) {
        nextRowsReady = false
        betweenFrames { old.forEach { kept.remove(it)?.release() } }
    }

    /** Lays the page out with [change] right away. Left to the next frame, it would make that one late. */
    private suspend fun betweenFrames(change: () -> Unit) {
        spareTime.await(atLeastMillis = PlaceRowMillis)
        change()
        // Told of the change only later, the list would lay itself out a second time.
        Snapshot.sendApplyNotifications()
        remeasurement?.forceRemeasure()
    }

    /** The rows on screen and one more each way. Those on screen are kept too: one of them is about to leave it. */
    private fun nextRows(): Set<PinnableContainer> {
        val onScreen = page.layoutInfo.visibleItemsInfo
        if (onScreen.isEmpty()) return emptySet()
        return (onScreen.first().index - 1..onScreen.last().index + 1).mapNotNullTo(mutableSetOf()) { rows[it] }
    }
}

/** One move leaves one row behind. */
private const val MostRowsLeftBehind = 2

/** What placing one row takes on a slow device. */
private const val PlaceRowMillis = 7L

/** The page's [TvPageRest], where it has any. */
internal val LocalTvPageRest = staticCompositionLocalOf<TvPageRest?> { null }

@Composable
internal fun rememberTvPageRest(page: LazyListState, turns: TvDrawTurns): TvPageRest {
    val spareTime = rememberTvSpareTime()
    val rest = remember(page, turns, spareTime) { TvPageRest(page, turns, spareTime) }
    LaunchedEffect(rest) { rest.prepareNextRows() }
    return rest
}

/** Tells the page that this is its row at [index]. Call it in the row's list item. */
@Composable
internal fun TvPageRest.Row(index: Int) {
    val row = LocalPinnableContainer.current ?: return
    DisposableEffect(this, index, row) {
        add(index, row)
        onDispose { remove(index, row) }
    }
}

/** Cuts the rows to their band, and at rest keeps them as one picture. */
internal fun Modifier.rowBand(rest: TvPageRest): Modifier = plainLayer {
    clip = true
    compositingStrategy = if (rest.isResting) CompositingStrategy.Offscreen else CompositingStrategy.Auto
}

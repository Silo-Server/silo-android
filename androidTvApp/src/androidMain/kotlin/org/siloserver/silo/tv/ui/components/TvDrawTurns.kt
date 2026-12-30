package org.siloserver.silo.tv.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.UnplacedAwareModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Lets the cards of a new row draw a few per frame. A card's first drawing
 * records its artwork, badges and texts, and a whole row of them at once takes
 * longer than a frame. The row is off screen or at its very edge by then, so
 * the last cards are there before there is anything to see. A row that a jump
 * puts in the middle of the screen draws at once.
 */
@Stable
internal class TvDrawTurns(private val page: LazyListState, private val scope: CoroutineScope) {
    private val waiting = mutableListOf<TvDrawTurnNode>()
    private var taken = 0

    /** Whether [card] may draw now. If not, it is asked to draw again in the next frame. */
    fun take(card: TvDrawTurnNode): Boolean {
        // Read without watching, or every card would draw again when the page stops.
        val isScrolling = Snapshot.withoutReadObservation { page.isScrollInProgress }
        if (if (isScrolling) card.isInPlainSight() else card.isOnScreen()) return true
        if (taken == 0 && waiting.isEmpty()) scope.launch { startNextFrame() }
        if (taken < if (isScrolling) CardsPerFrame else CardsPerFrameAhead) {
            taken++
            return true
        }
        waiting += card
        return false
    }

    /** Returns once the cards of rows just placed off screen are drawn. */
    suspend fun finish() {
        // The rows are placed in one of these.
        repeat(2) { withFrameNanos {} }
        while (waiting.isNotEmpty()) withFrameNanos {}
    }

    private suspend fun startNextFrame() = withFrameNanos {
        taken = 0
        val next = waiting.toList()
        waiting.clear()
        next.forEach { if (it.isAttached) it.invalidateDraw() }
    }

    private companion object {
        const val CardsPerFrame = 3

        /** Off screen, while nothing moves. There is no hurry, and the hero is fading in the same frames. */
        const val CardsPerFrameAhead = 1
    }
}

/** The page's [TvDrawTurns], where it has any. */
internal val LocalTvDrawTurns = staticCompositionLocalOf<TvDrawTurns?> { null }

@Composable
internal fun rememberTvDrawTurns(page: LazyListState): TvDrawTurns {
    val scope = rememberCoroutineScope()
    return remember(page, scope) { TvDrawTurns(page, scope) }
}

internal fun Modifier.drawsInTurn(turns: TvDrawTurns?): Modifier = if (turns == null) this else this then TvDrawTurnElement(turns)

private data class TvDrawTurnElement(val turns: TvDrawTurns) : ModifierNodeElement<TvDrawTurnNode>() {
    override fun create() = TvDrawTurnNode(turns)

    override fun update(node: TvDrawTurnNode) {
        node.turns = turns
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "drawsInTurn"
    }
}

internal class TvDrawTurnNode(var turns: TvDrawTurns) : Modifier.Node(), DrawModifierNode, UnplacedAwareModifierNode {
    private var isDrawn = false

    override fun ContentDrawScope.draw() {
        if (!isDrawn) isDrawn = turns.take(this@TvDrawTurnNode)
        if (isDrawn) drawContent()
    }

    fun isOnScreen(): Boolean = !requireLayoutCoordinates().boundsInRoot().isEmpty

    /** At least half of its height is on screen. */
    fun isInPlainSight(): Boolean {
        val card = requireLayoutCoordinates()
        val seen = card.boundsInRoot()
        return !seen.isEmpty && seen.height * 2 >= card.size.height
    }

    /** Compose drops a card's drawing when its row leaves the page, even where it keeps the card. */
    override fun onUnplaced() {
        isDrawn = false
    }

    override fun onDetach() {
        isDrawn = false
    }
}

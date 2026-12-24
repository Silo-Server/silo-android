package org.siloserver.silo.common.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.ParentDataModifier
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp

/**
 * A single-line row that shows as many whole children as fit, in order, and
 * drops the rest. A child is never moved to a second line, and is never cut
 * partway unless it opts in with [WholeTokenRowScope.shrinkable]. The row is
 * as wide as the children it shows, so a centering parent centers them.
 * Children are vertically centered.
 *
 * Children marked [WholeTokenRowScope.separator] (a "·") are not tokens: the
 * row shows one only between two shown tokens, so dropping a token never
 * leaves a separator at either end or two in a row.
 */
@Composable
fun WholeTokenRow(
    spacing: Dp,
    modifier: Modifier = Modifier,
    content: @Composable WholeTokenRowScope.() -> Unit,
) {
    Layout(content = { WholeTokenRowScope.content() }, modifier = modifier) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val flags = measurables.map { it.parentData as? TokenFlags ?: TokenFlags() }
        val widths = measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }

        // The separator written right after token [index], if any. A shown
        // token keeps it only when another token is shown after it.
        fun separatorAfter(index: Int): Int? = (index + 1).takeIf { it < measurables.size && flags[it].separator }

        // Width a token adds after [previous]: the gap, plus previous's separator and its gap.
        fun joinWidth(previous: Int?): Int = if (previous == null) {
            0
        } else {
            gap + (separatorAfter(previous)?.let { widths[it] + gap } ?: 0)
        }

        fun widthOf(tokens: List<Int>): Int =
            tokens.withIndex().sumOf { (k, index) -> joinWidth(tokens.getOrNull(k - 1)) + widths[index] }

        // Too wide: drop the tokens marked dropFirst before any other, the
        // highest rank first and, within a rank, the last first.
        val kept = measurables.indices.filterNot { flags[it].separator }.toMutableList()
        while (widthOf(kept) > constraints.maxWidth) {
            val rank = kept.maxOfOrNull { flags[it].dropRank }?.takeIf { it > 0 } ?: break
            kept.remove(kept.last { flags[it].dropRank == rank })
        }

        // Then keep the leading tokens that fit. A shrinkable token gives up
        // width for the tokens after it, down to a third of the width left.
        // Past that it takes all of it and ends the row, as any other token
        // that does not fit does.
        val shown = mutableListOf<Pair<Int, Int>>()
        var width = 0
        var previous: Int? = null
        for ((position, index) in kept.withIndex()) {
            val start = width + joinWidth(previous)
            val left = constraints.maxWidth - start
            val shrunk = if (flags[index].shrinkable) {
                (left - (widthOf(kept.drop(position)) - widths[index])).takeIf { it >= left / 3 }
            } else {
                null
            }
            val shownWidth = minOf(widths[index], shrunk ?: left)
            if (shownWidth < widths[index] && !(flags[index].shrinkable && left > 0)) break
            previous?.let(::separatorAfter)?.let { shown += it to widths[it] }
            shown += index to shownWidth
            if (shownWidth < widths[index] && shrunk == null) break
            width = start + shownWidth
            previous = index
        }

        val placeables = shown.map { (index, maxWidth) ->
            measurables[index].measure(Constraints(maxWidth = maxWidth, maxHeight = constraints.maxHeight))
        }
        val rowWidth = placeables.sumOf { it.width } + gap * (placeables.size - 1).coerceAtLeast(0)
        val height = (placeables.maxOfOrNull { it.height } ?: 0)
            .coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(rowWidth.coerceIn(constraints.minWidth, constraints.maxWidth), height) {
            var x = 0
            placeables.forEach { placeable ->
                placeable.placeRelative(x, (height - placeable.height) / 2)
                x += placeable.width + gap
            }
        }
    }
}

object WholeTokenRowScope {
    /**
     * When the row is too wide, drop this token before any unmarked one,
     * starting from the end. Tokens with a higher [rank] drop before those
     * with a lower one.
     */
    fun Modifier.dropFirst(rank: Int = 1): Modifier = this.then(TokenFlags(dropRank = rank.coerceAtLeast(1)))

    /**
     * When the row is too wide, narrow this token to make room for the ones
     * after it, or give it the width left, instead of dropping it. The token
     * must end its own overflow, usually with an ellipsis.
     */
    fun Modifier.shrinkable(): Modifier = this.then(TokenFlags(shrinkable = true))

    /**
     * This child separates the tokens either side of it, and shows only when
     * both of them do.
     */
    fun Modifier.separator(): Modifier = this.then(TokenFlags(separator = true))
}

private data class TokenFlags(
    val dropRank: Int = 0,
    val shrinkable: Boolean = false,
    val separator: Boolean = false,
) : ParentDataModifier {
    override fun Density.modifyParentData(parentData: Any?): Any {
        val current = parentData as? TokenFlags ?: TokenFlags()
        return TokenFlags(
            dropRank = maxOf(current.dropRank, dropRank),
            shrinkable = current.shrinkable || shrinkable,
            separator = current.separator || separator,
        )
    }
}

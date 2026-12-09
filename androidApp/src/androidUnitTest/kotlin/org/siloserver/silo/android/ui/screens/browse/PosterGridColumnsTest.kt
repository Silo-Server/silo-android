package org.siloserver.silo.android.ui.screens.browse

import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.MediaGridDefaults
import org.siloserver.silo.model.settings.CardPosterSize
import kotlin.test.Test
import kotlin.test.assertEquals

class PosterGridColumnsTest {
    /**
     * The library grid lays out GridCells.Fixed with the count it works out
     * itself, so its cards know their width. Each width must still get the
     * columns, and the narrowest column, that GridCells.Adaptive would give.
     */
    @Test
    fun matchesAdaptiveColumnsAtEveryWidth() {
        val spacing = MediaGridDefaults.PosterGridHorizontalSpacing
        for (scale in listOf(2f, 2.625f, 3f, 3.5f)) {
            val density = Density(scale)
            for (minCardWidth in CatalogViewDensity.entries.flatMap { d -> CardPosterSize.entries.map { d.minCardWidth * it.posterScale } }) {
                for (endPadding in listOf(16.dp, 32.dp)) {
                    for (maxWidth in 200..3200) {
                        val columns = density.posterGridColumns(maxWidth, 16.dp, endPadding, spacing, minCardWidth)
                        val available = with(density) { maxWidth - 16.dp.roundToPx() - endPadding.roundToPx() }
                        val adaptive = with(GridCells.Adaptive(minCardWidth)) {
                            density.calculateCrossAxisCellSizes(available, with(density) { spacing.roundToPx() })
                        }
                        val at = "width $maxWidth, density $scale, min $minCardWidth, end $endPadding"
                        assertEquals(adaptive.size, columns.count, at)
                        assertEquals(adaptive.min(), with(density) { columns.cellWidth.roundToPx() }, at)
                    }
                }
            }
        }
    }
}

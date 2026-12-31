package org.siloserver.silo.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.ParagraphIntrinsics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.resolveDefaults
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.tv.material3.LocalTextStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.model.section.SectionItem

/**
 * Shapes the hero's text for a card before the card is reached, away from the
 * main thread. Android keeps every word it has shaped, so the hero then only
 * has to place them, which is the smaller part of the work.
 */
@Composable
internal fun rememberTvMarqueeTextWarmer(): TvMarqueeTextWarmer {
    val base = LocalTextStyle.current
    val density = LocalDensity.current
    val fonts = LocalFontFamilyResolver.current
    val direction = LocalLayoutDirection.current
    return remember(base, density, fonts, direction) { TvMarqueeTextWarmer(base, density, fonts, direction) }
}

internal class TvMarqueeTextWarmer(
    private val base: TextStyle,
    private val density: Density,
    private val fonts: FontFamily.Resolver,
    private val direction: LayoutDirection,
) {
    suspend fun warm(item: SectionItem, showsLogo: Boolean) = withContext(Dispatchers.Default) {
        item.overview?.let { shape(it.take(MarqueeSynopsisChars), marqueeSynopsisStyle(base)) }
        if (!showsLogo) shape(item.seriesTitle ?: item.title, marqueeTitleStyle(base))
    }

    suspend fun warm(detail: TvMarqueeEnrichment) = withContext(Dispatchers.Default) {
        detail.detailLine?.let { shape(it, marqueeDetailStyle(base)) }
    }

    private fun shape(text: String, style: TextStyle) {
        if (text.isBlank()) return
        // Fonts are kept in snapshot state, as in Compose's own background shaping.
        Snapshot.withMutableSnapshot {
            ParagraphIntrinsics(
                text = text,
                style = resolveDefaults(style, direction),
                annotations = emptyList(),
                density = density,
                fontFamilyResolver = fonts,
            ).maxIntrinsicWidth
        }
    }
}

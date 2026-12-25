package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.book.bookCard
import org.siloserver.silo.android.ui.components.artworkType
import androidx.compose.runtime.remember
import org.siloserver.silo.android.ui.components.sharedArtworkAspectRatio
import org.siloserver.silo.viewmodel.DetailSeeds
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.MediaCard
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.cardYears
import org.siloserver.silo.common.i18n.text

/**
 * "More Like This" section — header plus a horizontal poster rail —
 * shown at the bottom of Movie / Series detail pages. Mirrors
 * `PhoneSimilarRail.swift`. Items are loaded eagerly by
 * [ItemDetailViewModel] and rendered as poster cards that open detail.
 *
 * The whole section (header included) stays hidden until the request
 * resolves with items — servers without media embeddings return an
 * empty/failed response, and an orphaned header would just read as a
 * broken row.
 */
@Composable
fun SimilarRail(
    items: List<BrowseItem>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isNotEmpty()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = modifier,
        ) {
            SectionHeader(title = stringResource(CommonR.string.detail_moreLikeThis))
            SimilarRailContent(items = items, onSelect = onSelect)
        }
    }
}

@Composable
private fun SimilarRailContent(
    items: List<BrowseItem>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rowState = rememberLazyListState()
    // Square covers when every title is an audiobook; one card height otherwise.
    val posterAspectRatio = remember(items) { sharedArtworkAspectRatio(items.map { it.artworkType }) }
    DeferImagePresentationWhileScrolling(rowState) {
    LazyRow(
        state = rowState,
        contentPadding = PaddingValues(horizontal = SafePadding),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        items(
            items,
            key = { it.contentId },
            contentType = { "similar-item" },
        ) { item ->
            MediaCard(
                title = item.title,
                posterUrl = item.posterUrl,
                posterThumbhash = item.posterThumbhash,
                detailBackdropUrl = item.backdropUrl,
                detailBackdropThumbhash = item.backdropThumbhash,
                subtitle = item.cardYears()?.text().takeIf { item.bookCard == null },
                    book = item.bookCard,
                    year = item.year,
                subtitleMaxLines = 1,
                type = item.type,
                userState = null,
                progress = null,
                onClick = {
                    DetailSeeds.offer(item)
                    onSelect(item.contentId)
                },
                artworkAspectRatio = posterAspectRatio,
                overlay = org.siloserver.silo.overlays.OverlayDataExtractor.fromBrowseItem(item),
                sharedContentId = item.contentId,
                widthIsExact = true,
            )
        }
    }
    }
}

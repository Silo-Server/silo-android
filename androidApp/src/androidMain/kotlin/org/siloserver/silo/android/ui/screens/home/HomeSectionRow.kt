package org.siloserver.silo.android.ui.screens.home

import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.book.bookCard
import org.siloserver.silo.model.book.stateId
import org.siloserver.silo.android.ui.metadata.MetadataTarget
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import org.siloserver.silo.android.ui.components.CollectionPosterRow
import org.siloserver.silo.android.ui.components.rememberCollectionOwnerName
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.model.section.SectionCollectionCard
import androidx.compose.ui.Modifier
import org.siloserver.silo.android.ui.components.CardStyle
import org.siloserver.silo.android.ui.components.MediaCardActions
import org.siloserver.silo.android.ui.components.MediaRow
import org.siloserver.silo.android.ui.components.RowTitleAction
import org.siloserver.silo.common.i18n.sectionTitle
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SECTION_ROW_MAX_ITEMS
import org.siloserver.silo.model.section.cappedForRow
import org.siloserver.silo.model.section.offersExploreAll
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.viewmodel.HomeDismissal

/**
 * Renders a single home screen section as a horizontal row of media cards.
 *
 * Wraps [MediaRow] with section-specific logic such as determining whether
 * to show progress bars (for "continue watching" type sections). A row with
 * a full page shows at most [SECTION_ROW_MAX_ITEMS] cards, and while it
 * [offersExploreAll] it ends with an "Explore all" card that opens that page.
 *
 * @param section The resolved section containing items.
 * @param onItemClick Callback with content ID when a card is tapped.
 * @param onExploreAllClick Opens the row's full page. Null keeps every card
 *  and hides "Explore all".
 * @param onCollectionClick Opens a card of a row of collections
 *  ([ResolvedSection.isCollectionRow]). Such a row shows nothing without it.
 * @param activeProfileId The viewing profile, which decides whether a personal
 *  collection's card names the profile that made it.
 * @param titleActions What a long press on the title offers.
 * @param modifier Compose modifier.
 */
@Composable
fun HomeSectionRow(
    section: ResolvedSection,
    onItemClick: (String) -> Unit,
    onItemPlay: ((SectionItem) -> Unit)? = null,
    onExploreAllClick: (() -> Unit)? = null,
    onSetWatched: ((String, Boolean) -> Unit)? = null,
    onToggleFavorite: ((String, Boolean) -> Unit)? = null,
    onToggleWatchlist: ((String, Boolean) -> Unit)? = null,
    /** Removes a Continue Watching or Next Up card; see [HomeDismissal]. */
    onRemoveFromHome: ((SectionItem) -> Unit)? = null,
    onCenteredContinueWatchingItemChanged: ((SectionItem?) -> Unit)? = null,
    onCollectionClick: ((SectionCollectionCard) -> Unit)? = null,
    activeProfileId: String? = null,
    /** Off on a Movies- or Series-scoped library page; see [CollectionPosterRow]. */
    showCollectionCounts: Boolean = true,
    titleActions: List<RowTitleAction> = emptyList(),
    modifier: Modifier = Modifier,
) {
    if (section.isCollectionRow) {
        if (section.collections.isNotEmpty() && onCollectionClick != null) {
            HomeCollectionRow(section, onCollectionClick, activeProfileId, showCollectionCounts, titleActions, modifier)
        }
        return
    }
    if (section.items.isEmpty()) return
    // Rows with a full page (Home and library rows) cap their cards; the
    // page holds the rest. For You rows have no page, so they show all.
    val capped = onExploreAllClick != null
    val rowItems = remember(section.items, capped) { if (capped) section.cappedForRow().items else section.items }

    val isContinueWatching = section.sectionType == "continue_watching" ||
        section.sectionType == "in_progress"
    val showProgress = isContinueWatching
    val offersRemoval = onRemoveFromHome != null && section.sectionType in HomeDismissal.sectionTypes

    // A row of audiobooks or books keeps its cover cards even when it resumes:
    // a cover has no backdrop, so a 16:9 still would crop it. The poster card
    // carries its own progress bar (iOS HomeFeedRow, TV Continue Listening).
    val isCoverRow = rowItems.all { isAudiobookItemType(it.type) || it.bookCard != null }
    val useBackdrop = !isCoverRow && (showProgress || section.sectionType == "next_up")
    val cardStyle = if (useBackdrop) CardStyle.Backdrop else CardStyle.Poster

    MediaRow(
        title = sectionTitle(section),
        items = rowItems,
        onItemClick = onItemClick,
        onExploreAllClick = onExploreAllClick?.takeIf { section.offersExploreAll },
        titleActions = titleActions,
        // Direct resume only where a resume point exists — the CW/next-up rows.
        onItemPlay = if (useBackdrop) onItemPlay else null,
        showProgress = showProgress,
        cardStyle = cardStyle,
        icon = if (isContinueWatching) Icons.Filled.PlayCircle else null,
        modifier = modifier,
        cardActions = { item ->
            sectionCardActions(
                item, section.libraryId, onSetWatched, onToggleFavorite, onToggleWatchlist,
                onRemoveFromHome = onRemoveFromHome.takeIf { offersRemoval },
            )
        },
        onCenteredItemChanged = if (isContinueWatching) onCenteredContinueWatchingItemChanged else null,
    )
}

/** A row card's menu. Finished marks the card itself; favorite and watchlist are its title's, for an edition its book's. */
internal fun sectionCardActions(
    item: SectionItem,
    libraryId: String?,
    onSetWatched: ((String, Boolean) -> Unit)?,
    onToggleFavorite: ((String, Boolean) -> Unit)?,
    onToggleWatchlist: ((String, Boolean) -> Unit)?,
    onRemoveFromHome: ((SectionItem) -> Unit)?,
): MediaCardActions {
    val dismissal = if (onRemoveFromHome != null) HomeDismissal.of(item) else null
    return MediaCardActions(
        metadata = MetadataTarget(item.contentId, item.type, item.title, libraryId, card = true),
        onSetWatched = onSetWatched?.let { cb -> { watched -> cb(item.contentId, watched) } },
        onToggleFavorite = onToggleFavorite?.let { cb -> { fav -> cb(item.stateId, fav) } },
        onToggleWatchlist = onToggleWatchlist?.let { cb -> { wl -> cb(item.stateId, wl) } },
        onRemoveFromHome = dismissal?.let { { onRemoveFromHome?.invoke(item) } },
        removeFromHomeLabel = dismissal?.menuLabel.orEmpty(),
    )
}

/**
 * A row of collections. A personal collection another profile of the account
 * made reads "by Name" (web `CollectionPosterCard`); the names come from the
 * account's cached profile list, and an unknown name shows the item count.
 */
@Composable
private fun HomeCollectionRow(
    section: ResolvedSection,
    onCollectionClick: (SectionCollectionCard) -> Unit,
    activeProfileId: String?,
    showCounts: Boolean,
    titleActions: List<RowTitleAction>,
    modifier: Modifier,
) {
    val ownerName = rememberCollectionOwnerName(activeProfileId)
    CollectionPosterRow(
        title = sectionTitle(section),
        cards = section.collections,
        onCardClick = onCollectionClick,
        byline = { card ->
            ownerName(card)?.let { stringResourceWithNames(CommonR.string.collections_posterCard_byOwner, it) }
        },
        modifier = modifier,
        showCounts = showCounts,
        titleActions = titleActions,
    )
}

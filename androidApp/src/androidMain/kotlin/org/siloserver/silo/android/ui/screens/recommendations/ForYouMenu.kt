package org.siloserver.silo.android.ui.screens.recommendations

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LocalMovies
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.SectionMenuHeading
import org.siloserver.silo.android.ui.components.SectionToolbarMenu
import org.siloserver.silo.android.ui.components.SiloMenuDivider
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.screens.browse.rememberCatalogGridState
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isTvItemType
import org.siloserver.silo.viewmodel.RecommendationsViewModel

internal enum class ForYouPage(@StringRes val title: Int, val icon: ImageVector) {
    Recommendations(CommonR.string.topBar_forYou, Icons.Filled.ViewAgenda),
    Watchlist(CommonR.string.personal_watchlist_title, Icons.Filled.Bookmark),
    Favorites(CommonR.string.personal_favorites_title, Icons.Filled.Favorite),
}

internal enum class ForYouMedia(@StringRes val title: Int, val icon: ImageVector, val catalogType: String?) {
    All(CommonR.string.search_filter_all, Icons.Filled.Layers, null),
    Movies(CommonR.string.personal_filter_movies, Icons.Filled.LocalMovies, "movie"),
    Shows(CommonR.string.personal_filter_tvShows, Icons.Filled.Tv, "series"),
    Audiobooks(CommonR.string.topBar_audiobooks, Icons.Filled.Headphones, "audiobook");

    fun includes(type: String): Boolean = when (this) {
        All -> true
        Movies -> type.equals("movie", ignoreCase = true)
        Shows -> isTvItemType(type) || type.equals("show", ignoreCase = true)
        Audiobooks -> isAudiobookItemType(type)
    }
}

internal class ForYouMenuState(
    val page: ForYouPage,
    val media: ForYouMedia,
    val showAudiobooks: Boolean,
    val showingFallback: Boolean,
    val feed: LazyListState,
    val grid: LazyGridState,
    /** Scrolls the page on screen to its top. */
    val scrollToTop: suspend () -> Unit,
    val selectPage: (ForYouPage) -> Unit,
    val selectMedia: (ForYouMedia) -> Unit,
)

@Composable
internal fun rememberForYouMenuState(
    viewModel: RecommendationsViewModel,
    onPageChanged: (startsAtTop: Boolean) -> Unit,
): ForYouMenuState {
    // Only an implicit visit can fall back to Watchlist. An explicit selection
    // stays on that page even when the server has no recommendations.
    val state by viewModel.uiState.collectAsState()
    var selection by rememberSaveable { mutableStateOf<ForYouPage?>(null) }
    val fallback = selection == null && !state.isLoading && state.error == null && state.sections.isEmpty()
    val page = selection ?: if (fallback) ForYouPage.Watchlist else ForYouPage.Recommendations

    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("for_you", Context.MODE_PRIVATE) }
    var preferred by remember(prefs) {
        val saved = prefs.getString("media_type", null)
        mutableStateOf(ForYouMedia.entries.firstOrNull { it.catalogType == saved } ?: ForYouMedia.All)
    }
    val settings: PlayerSettingsStore = koinInject()
    val showAudiobooks by settings.showAudiobooksFlow.collectAsState(initial = true)
    val media = if (!showAudiobooks && preferred == ForYouMedia.Audiobooks) ForYouMedia.All else preferred
    val feed = rememberLazyListState()
    val watchlist = rememberCatalogGridState()
    val favorites = rememberCatalogGridState()
    val grid = if (page == ForYouPage.Favorites) favorites else watchlist
    val scope = rememberCoroutineScope()
    val scrollToTop: suspend () -> Unit = {
        // Empty and loading pages have no attached list to animate.
        if (page == ForYouPage.Recommendations) {
            if (feed.canScrollBackward) feed.animateScrollToItem(0)
        } else if (grid.canScrollBackward) {
            grid.animateScrollToItem(0)
        }
    }

    return ForYouMenuState(
        page = page,
        media = media,
        showAudiobooks = showAudiobooks,
        showingFallback = fallback,
        feed = feed,
        grid = grid,
        scrollToTop = scrollToTop,
        selectPage = { next ->
            selection = next
            if (next == page) scope.launch { scrollToTop() }
            onPageChanged(next == page)
        },
        selectMedia = { next ->
            preferred = next
            prefs.edit { putString("media_type", next.catalogType) }
            if (next != media) {
                feed.requestScrollToItem(0)
                watchlist.requestScrollToItem(0)
                favorites.requestScrollToItem(0)
                onPageChanged(true)
            }
        },
    )
}

@Composable
internal fun ForYouHeader(menu: ForYouMenuState) {
    Column(Modifier.semantics(mergeDescendants = true) { heading() }) {
        Text(
            text = stringResource(
                if (menu.page == ForYouPage.Recommendations) CommonR.string.forYou_recommendations else menu.page.title,
            ),
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (menu.media != ForYouMedia.All) {
            Text(
                text = stringResource(menu.media.title),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun ForYouSectionMenu(menu: ForYouMenuState, onCollectionsClick: () -> Unit) {
    SectionToolbarMenu(stringResource(menu.page.title), menu.page.icon) { close ->
        ForYouPage.entries.forEach { page ->
            SiloMenuItem(
                label = stringResource(page.title),
                icon = page.icon,
                checked = menu.page == page,
                onClick = {
                    close()
                    menu.selectPage(page)
                },
            )
        }
        // Opens its own page: the media types below don't apply to collections.
        SiloMenuItem(
            label = stringResource(CommonR.string.collections_title),
            icon = Icons.Filled.CollectionsBookmark,
            alignWithChoices = true,
            onClick = {
                close()
                onCollectionsClick()
            },
        )
        SiloMenuDivider()
        SectionMenuHeading(stringResource(CommonR.string.personal_mediaType))
        ForYouMedia.entries.forEach { type ->
            if (type != ForYouMedia.Audiobooks || menu.showAudiobooks) {
                SiloMenuItem(
                    label = stringResource(type.title),
                    icon = type.icon,
                    checked = menu.media == type,
                    onClick = {
                        close()
                        menu.selectMedia(type)
                    },
                )
            }
        }
    }
}

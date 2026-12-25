package org.siloserver.silo.android.ui.screens.libraries

import org.siloserver.silo.model.navigation.holdsBothBookFormats
import org.siloserver.silo.model.navigation.holdsEbooks
import org.siloserver.silo.model.navigation.holdsAudiobooks
import org.siloserver.silo.model.book.BookFormats
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.components.SectionMenuHeading
import org.siloserver.silo.android.ui.components.SectionToolbarMenu
import org.siloserver.silo.android.ui.components.SiloMenuDivider
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.theme.SiloNavPillBorder
import org.siloserver.silo.android.ui.theme.SiloNavPillSurface
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.model.personal.UserLibrary

private const val SelectionMillis = 220

/** The library's name, with its size (or kind) underneath: the phone Libraries header's title. */
@Composable
internal fun LibraryHeaderTitle(
    library: UserLibrary?,
    count: Int?,
    mediaScope: String?,
    kindLabel: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.semantics(mergeDescendants = true) { heading() },
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Text(
            text = library?.name ?: stringResource(CommonR.string.library_libraries),
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = if (library != null && count != null) libraryCountLabel(count, library, mediaScope) else kindLabel,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** "1,284 movies": a library's size, named for what it holds (iOS `libraryCountLabel`). */
@Composable
private fun libraryCountLabel(count: Int, library: UserLibrary, mediaScope: String?): String {
    val type = library.type.trim().lowercase()
    val plural = when {
        type in BookTypes -> CommonR.plurals.library_collectionCard_books
        mediaScope == "movie" -> CommonR.plurals.library_collectionCard_movies
        mediaScope == "series" -> CommonR.plurals.library_collectionCard_shows
        type in SeriesTypes -> CommonR.plurals.library_collectionCard_shows
        type in MovieTypes -> CommonR.plurals.library_collectionCard_movies
        else -> CommonR.plurals.library_titleCount
    }
    return pluralStringResource(plural, count, count, LocaleFormat.groupedCount(count, currentNumberLocale()))
}

/**
 * What [this] library can be narrowed to; null is all of it. A mixed library
 * shows its movies or its series, and opens on Movies. A books library that
 * holds both formats opens on all its books. Others have the one entry.
 */
internal fun UserLibrary.mediaScopes(showAudiobooks: Boolean): List<String?> = when {
    type.trim().lowercase() == "mixed" -> listOf("movie", "series")
    holdsBothBookFormats -> buildList {
        add(null)
        if (showAudiobooks) add(BookFormats.AUDIOBOOK)
        add(BookFormats.EBOOK)
    }
    else -> listOf(null)
}

/** What of a library is shown, such as a mixed one's Movies or Series: one full-width segmented control under the header. */
@Composable
internal fun LibraryScopeSwitch(
    scopes: List<String?>,
    mediaScope: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = scopes.map { scope ->
        scope to stringResource(
            when (scope) {
                "movie" -> CommonR.string.filters_value_movie
                "series" -> CommonR.string.filters_value_series
                BookFormats.AUDIOBOOK -> CommonR.string.library_kind_audiobooks
                BookFormats.EBOOK -> CommonR.string.library_kind_ebooks
                else -> CommonR.string.search_filter_all
            },
        )
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .clip(CircleShape)
            .background(SiloNavPillSurface)
            .border(1.dp, SiloNavPillBorder, CircleShape)
            .padding(3.dp)
            .selectableGroup(),
    ) {
        options.forEach { (scope, label) ->
            val selected = scope == mediaScope
            val fill by animateColorAsState(
                targetValue = if (selected) Color.White.copy(alpha = 0.22f) else Color.Transparent,
                animationSpec = tween(SelectionMillis),
                label = "scopeFill",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(fill)
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(scope) }),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    fontSize = 14.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
internal fun LibrarySectionMenu(
    library: UserLibrary,
    libraries: List<UserLibrary>,
    tabs: List<LibrariesSubtab>,
    selectedTab: LibrariesSubtab,
    onTabSelected: (LibrariesSubtab) -> Unit,
    onPickLibrary: (Int) -> Unit,
) {
    SectionToolbarMenu(stringResource(selectedTab.labelRes), selectedTab.icon) { close ->
        tabs.forEach { tab ->
            SiloMenuItem(
                label = stringResource(tab.labelRes),
                icon = tab.icon,
                checked = tab == selectedTab,
                onClick = {
                    close()
                    onTabSelected(tab)
                },
            )
        }
        if (libraries.size > 1) {
            val groups = LibraryMenuGroup.grouped(libraries)
            groups.forEach { (group, members) ->
                SiloMenuDivider()
                if (groups.size > 1) SectionMenuHeading(stringResource(group.titleRes))
                members.forEach { member ->
                    SiloMenuItem(
                        label = member.name,
                        icon = libraryIcon(member.type),
                        checked = member.id == library.id,
                        onClick = {
                            close()
                            onPickLibrary(member.id)
                        },
                    )
                }
            }
        }
    }
}

private val LibrariesSubtab.icon: ImageVector
    get() = when (this) {
        LibrariesSubtab.Recommended -> Icons.Outlined.ViewAgenda
        LibrariesSubtab.Browse -> Icons.Filled.Apps
        LibrariesSubtab.Collections -> Icons.Outlined.Layers
    }

private val LibrariesSubtab.labelRes: Int
    get() = when (this) {
        LibrariesSubtab.Recommended -> CommonR.string.library_recommended
        LibrariesSubtab.Browse -> CommonR.string.library_browse
        LibrariesSubtab.Collections -> CommonR.string.library_collections
    }

private val BookTypes = setOf("books", "audiobook", "audiobooks", "ebook", "ebooks")
private val SeriesTypes = setOf("series", "tv", "shows")
private val MovieTypes = setOf("movies", "movie")

/** What you do with a library: the library menu's groups, in this order. */
internal enum class LibraryMenuGroup(val titleRes: Int) {
    Watch(CommonR.string.shell_tab_libraries),
    Listen(CommonR.string.library_switcher_listen),
    /** Libraries with both audiobooks and ebooks: neither Listen nor Read alone. */
    Books(CommonR.string.library_switcher_books),
    Read(CommonR.string.library_switcher_read),
    ;

    companion object {
        /** Libraries of a kind the app does not know fall under Watch, so none is dropped. */
        fun of(library: UserLibrary): LibraryMenuGroup = when {
            library.holdsBothBookFormats -> Books
            library.holdsAudiobooks || library.type.trim().lowercase() == "music" -> Listen
            library.holdsEbooks -> Read
            else -> Watch
        }

        /** Groups in Watch, Listen, Books, Read order, skipping empty ones; libraries keep their order. */
        fun grouped(libraries: List<UserLibrary>): List<Pair<LibraryMenuGroup, List<UserLibrary>>> {
            val byGroup = libraries.groupBy(::of)
            return entries.mapNotNull { group -> byGroup[group]?.let { group to it } }
        }
    }
}

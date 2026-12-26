package org.siloserver.silo.android.ui.screens.libraries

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
import androidx.compose.material.icons.outlined.LiveTv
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
        type in AudiobookTypes -> CommonR.plurals.library_collectionCard_books
        mediaScope == "movie" -> CommonR.plurals.library_collectionCard_movies
        mediaScope == "series" -> CommonR.plurals.library_collectionCard_shows
        type in SeriesTypes -> CommonR.plurals.library_collectionCard_shows
        type in MovieTypes -> CommonR.plurals.library_collectionCard_movies
        else -> CommonR.plurals.library_titleCount
    }
    return pluralStringResource(plural, count, count, LocaleFormat.groupedCount(count, currentNumberLocale()))
}

/** A mixed library's Movies / Series switch: one full-width segmented control under the header. */
@Composable
internal fun LibraryScopeSwitch(
    mediaScope: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = listOf(
        "movie" to stringResource(CommonR.string.filters_value_movie),
        "series" to stringResource(CommonR.string.filters_value_series),
    )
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
    /** Null without a library, which leaves Live TV as the only entry. */
    library: UserLibrary?,
    libraries: List<UserLibrary>,
    tabs: List<LibrariesSubtab>,
    selectedTab: LibrariesSubtab,
    onTabSelected: (LibrariesSubtab) -> Unit,
    onPickLibrary: (Int) -> Unit,
    /** Opens Live TV; null hides the entry. */
    onLiveTvClick: (() -> Unit)?,
) {
    SectionToolbarMenu(stringResource(selectedTab.labelRes), selectedTab.icon) { close ->
        if (library != null) tabs.forEach { tab ->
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
        // Live TV sits above the libraries, where it is seen without scrolling.
        if (onLiveTvClick != null) {
            if (library != null) SiloMenuDivider()
            SiloMenuItem(
                label = stringResource(CommonR.string.tv_title),
                icon = Icons.Outlined.LiveTv,
                onClick = {
                    close()
                    onLiveTvClick()
                },
            )
        }
        if (library != null && libraries.size > 1) {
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

private val AudiobookTypes = setOf("audiobook", "audiobooks")
private val SeriesTypes = setOf("series", "tv", "shows")
private val MovieTypes = setOf("movies", "movie")

/** What you do with a library: the library menu's groups, in this order. */
internal enum class LibraryMenuGroup(val titleRes: Int) {
    Watch(CommonR.string.shell_tab_libraries),
    Listen(CommonR.string.library_switcher_listen),
    Read(CommonR.string.library_switcher_read),
    ;

    companion object {
        /** Libraries of a kind the app does not know fall under Watch, so none is dropped. */
        fun of(library: UserLibrary): LibraryMenuGroup = when (library.type.trim().lowercase()) {
            "audiobook", "audiobooks", "music" -> Listen
            "book", "books", "ebook", "ebooks", "comic", "comics", "manga" -> Read
            else -> Watch
        }

        /** Groups in Watch, Listen, Read order, skipping empty ones; libraries keep their order. */
        fun grouped(libraries: List<UserLibrary>): List<Pair<LibraryMenuGroup, List<UserLibrary>>> {
            val byGroup = libraries.groupBy(::of)
            return entries.mapNotNull { group -> byGroup[group]?.let { group to it } }
        }
    }
}

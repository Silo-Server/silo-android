package org.siloserver.silo.tv.ui.shell

import androidx.compose.material.icons.rounded.GridView
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.siloserver.silo.common.plugins.PluginAppsActivity
import org.siloserver.silo.common.plus.SiloPlusThemes
import org.siloserver.silo.tv.ui.theme.DarkBackground
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.SiloSecondaryText
import org.siloserver.silo.common.R as CommonR

/** Width the sidebar keeps for itself; it widens over the content while focused. */
internal val TvPlusRailWidth = 76.dp
private val TvPlusRailOpenWidth = 248.dp

/**
 * Silo+ on TV: the menu as a sidebar on the left instead of Silo's top bar
 * (Themes & fonts → Menu). Icons only until it has focus, then it widens to
 * show labels. Left from the content's left edge reaches it; Right goes back.
 */
@Composable
internal fun TvPlusSideRail(
    destinations: List<TvRootDestination>,
    selectedRoot: TvRootDestination?,
    isSearchActive: Boolean,
    onSearch: () -> Unit,
    onSelectRoot: (TvRootDestination) -> Unit,
    onSelectTab: (TvLibraryTabType) -> Unit,
    onProfile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focused = remember { mutableStateMapOf<String, Boolean>() }
    val open = focused.values.any { it }
    val width by animateDpAsState(if (open) TvPlusRailOpenWidth else TvPlusRailWidth, label = "plusRailWidth")
    val inset = SiloPlusThemes.insetFraction

    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(width)
            .background(
                Brush.horizontalGradient(
                    if (open) listOf(DarkBackground.copy(alpha = 0.97f), DarkBackground.copy(alpha = 0.9f))
                    else listOf(DarkBackground.copy(alpha = 0.85f), DarkBackground.copy(alpha = 0.55f)),
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(start = 12.dp, end = 12.dp, top = (28 + inset * 300).dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (open) "Silo+" else "S+",
                color = SiloOnSurface,
                fontSize = 20.sp,
                fontWeight = FontWeight.Black,
                modifier = Modifier.padding(start = 12.dp, bottom = 14.dp),
            )
            RailItem(open, focused, "search", Icons.Outlined.Search, stringResource(CommonR.string.topBar_search), isSearchActive, onSearch)
            destinations.forEach { dest ->
                when (dest) {
                    TvRootDestination.Home -> RailItem(open, focused, "home", Icons.Rounded.Home, stringResource(CommonR.string.topBar_home), selectedRoot == dest) { onSelectRoot(dest) }
                    is TvRootDestination.LibraryType -> RailItem(open, focused, 
                        "lib-" + dest.type.name,
                        when (dest.type) {
                            TvLibraryTabType.Movies -> Icons.Rounded.Movie
                            TvLibraryTabType.Series -> Icons.Rounded.Tv
                            TvLibraryTabType.Music -> Icons.Rounded.MusicNote
                            TvLibraryTabType.Audiobooks -> Icons.Rounded.AutoStories
                        },
                        stringResource(dest.type.titleRes),
                        selectedRoot == dest,
                    ) { onSelectTab(dest.type) }
                    TvRootDestination.ForYou -> RailItem(open, focused, "foryou", Icons.Rounded.Star, stringResource(CommonR.string.topBar_forYou), selectedRoot == dest) { onSelectRoot(dest) }
                    TvRootDestination.Calendar -> RailItem(open, focused, "calendar", Icons.Rounded.CalendarMonth, stringResource(CommonR.string.topBar_calendar), selectedRoot == dest) { onSelectRoot(dest) }
                }
            }
            RailItem(open, focused, "livetv", Icons.Rounded.LiveTv, "Live TV", false) { PluginAppsActivity.startLiveTv(context) }
            RailItem(open, focused, "games", Icons.Rounded.SportsEsports, "Games", false) { org.siloserver.silo.common.games.GamesActivity.start(context) }
            RailItem(open, focused, "multiview", Icons.Rounded.GridView, "Multi view", false) {
                org.siloserver.silo.common.plugins.MultiViewActivity.start(context)
            }
            RailItem(open, focused, "siloservers", Icons.Rounded.Dns, "Silo servers", false) {
                org.siloserver.silo.common.emby.MediaServersActivity.start(context)
            }
            RailItem(open, focused, "emby", org.siloserver.silo.common.emby.MediaServerBadge.Emby, "Emby", false) {
                org.siloserver.silo.common.emby.EmbyActivity.start(context, org.siloserver.silo.common.emby.EmbyClient.EMBY)
            }
            RailItem(open, focused, "jellyfin", org.siloserver.silo.common.emby.MediaServerBadge.Jellyfin, "Jellyfin", false) {
                org.siloserver.silo.common.emby.EmbyActivity.start(context, org.siloserver.silo.common.emby.EmbyClient.JELLYFIN)
            }
            RailItem(open, focused, "plex", org.siloserver.silo.common.emby.MediaServerBadge.Plex, "Plex", false) {
                org.siloserver.silo.common.emby.EmbyActivity.start(context, org.siloserver.silo.common.emby.EmbyClient.PLEX)
            }
            RailItem(open, focused, "apps", Icons.Rounded.Apps, "Apps", false) { PluginAppsActivity.start(context) }
            Spacer(Modifier.weight(1f))
            RailItem(open, focused, "profile", Icons.Rounded.Person, "Profile & settings", false, onProfile)
        }
    }
}

@Composable
private fun RailItem(
    open: Boolean,
    focusedMap: MutableMap<String, Boolean>,
    key: String,
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val isFocused = focusedMap[key] == true
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(shape)
            .background(
                when {
                    isFocused -> FocusedContainer
                    selected -> Color.White.copy(alpha = 0.12f)
                    else -> Color.Transparent
                },
            )
            .then(if (selected && !isFocused) Modifier.border(1.dp, Color.White.copy(alpha = 0.18f), shape) else Modifier)
            .onFocusChanged { focusedMap[key] = it.isFocused }
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (isFocused) FocusedContent else if (selected) SiloOnSurface else SiloSecondaryText,
            modifier = Modifier.size(24.dp),
        )
        if (open) {
            Text(
                text = label,
                color = if (isFocused) FocusedContent else SiloOnSurface,
                fontSize = 16.sp,
                fontWeight = if (selected || isFocused) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 16.dp),
            )
        }
    }
}

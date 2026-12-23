package org.siloserver.silo.android.ui.components

import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.common.ui.components.avatarRef
import org.siloserver.silo.model.profile.Profile
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

/**
 * Shared vocabulary for the phone tab headers, mirroring iOS's
 * `siloRootToolbar`: the page's own action, Search and Remote share one glass
 * pill, and the profile picture sits in a glass circle beside it. Libraries,
 * Calendar and the shared [MainAppTopBar] all draw from here so every tab's
 * header reads as one bar.
 */

/** Between the pill of actions and the profile circle. */
val TopBarActionSpacing = 12.dp

/** Height of the header's glass. */
val TopBarGlassHeight = 44.dp

/** Width of each button in the header's pills. */
private val TopBarPillButtonWidth = 50.dp

/**
 * Page edge margin for top controls. Home, the shared tab bar, Libraries'
 * title, and the back buttons on item/person detail all use it, so the
 * controls do not shift horizontally when moving between pages.
 */
val TopBarEdgeMargin = 16.dp

/**
 * Extra inset below the status bar for a page's top controls — deliberately
 * zero. Every page's controls sit on the same line, directly under the status
 * bar. Pages used to disagree by 0, 4, or 8dp, so the buttons jumped a few
 * pixels on every navigation.
 */
val TopBarRowTopInset = 0.dp

/** Height of the row that holds the page title and the trailing actions. */
val TabHeaderRowHeight = 48.dp

/** Gap above the optional Movies / Series switch in Libraries. */
val TabHeaderPillGap = 8.dp

/** Gap between the last header control and the first content row. */
val TabContentGap = 12.dp

/** Space below the status bar for tabs with a single header row. */
val TabContentTop = TopBarRowTopInset + TabHeaderRowHeight + TabContentGap

/** Scroll distance over which a tab header's glass fades in. */
private val TopBarGlassFadeDistance = 80.dp

/**
 * Where a tab's scrolling content reports how far it sits under the shared
 * [MainAppTopBar], from 0 (at rest) to 1 (glass fully on). Only For You and
 * Downloads provide it; elsewhere the reporters below do nothing.
 */
val LocalTabHeaderScrim = staticCompositionLocalOf<MutableFloatState?> { null }

/** How far [state]'s content sits under a header the tab draws itself, from 0 (at rest) to 1 (glass fully on). */
@Composable
fun rememberTabHeaderScrim(state: LazyListState): State<Float> {
    val fadePx = with(LocalDensity.current) { TopBarGlassFadeDistance.toPx() }
    return remember(state, fadePx) {
        derivedStateOf { headerScrim(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset, fadePx) }
    }
}

private fun headerScrim(index: Int, offset: Int, fadePx: Float): Float =
    if (index > 0) 1f else (offset / fadePx).coerceIn(0f, 1f)

/** Reports [state]'s scroll position to [LocalTabHeaderScrim]. */
@Composable
fun ReportTabHeaderScrim(state: LazyListState) {
    ReportTabHeaderScrim(state) { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
}

/** Reports [state]'s scroll position to [LocalTabHeaderScrim]. */
@Composable
fun ReportTabHeaderScrim(state: LazyGridState) {
    ReportTabHeaderScrim(state) { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
}

/**
 * Derived from the list's own position, like Libraries' chrome, so the glass
 * is right after a restored scroll position (returning to the tab) as well as
 * while scrolling. Clears the glass when the list leaves composition.
 */
@Composable
private fun ReportTabHeaderScrim(key: Any, position: () -> Pair<Int, Int>) {
    val sink = LocalTabHeaderScrim.current ?: return
    val fadePx = with(LocalDensity.current) { TopBarGlassFadeDistance.toPx() }
    LaunchedEffect(key, sink, fadePx) {
        snapshotFlow {
            val (index, offset) = position()
            headerScrim(index, offset, fadePx)
        }.collect { sink.floatValue = it }
    }
    DisposableEffect(key, sink) {
        onDispose { sink.floatValue = 0f }
    }
}

/**
 * A plain 40dp hit target: the glyph only, no disc, no border, no shadow.
 * The one exception is [isActive], where a filled disc is carrying state
 * (the remote button while it is controlling a TV) rather than decoration.
 *
 * Header buttons used to draw a translucent white disc in imitation of iOS
 * glass. Without a live blur behind it that is just a light wash sitting on
 * the page, and it read as out of place on Android.
 */
@Composable
fun TopBarIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isActive: Boolean = false,
    width: Dp = TopBarPillButtonWidth,
    content: @Composable BoxScope.() -> Unit,
) {
    // Laid out at the glass's own size. Touches still reach it from 48dp around its centre.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier,
            color = if (isActive) Color.White.copy(alpha = 0.18f) else Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = CircleShape,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
        ) {
            Box(
                modifier = Modifier.size(width, TopBarGlassHeight),
                contentAlignment = Alignment.Center,
                content = content,
            )
        }
    }
}

/** The selected page opens a menu of sections and their available filters. */
@Composable
internal fun SectionToolbarMenu(
    title: String,
    icon: ImageVector,
    content: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val close = { expanded = false }
    val sections = stringResource(CommonR.string.library_page_a11ySections)
    Box {
        TopBarIconButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics { stateDescription = title },
        ) {
            Icon(icon, contentDescription = sections, modifier = Modifier.size(22.dp))
        }
        SiloDropdownMenu(expanded = expanded, onDismissRequest = close) {
            content(close)
        }
    }
}

@Composable
internal fun SectionMenuHeading(title: String) {
    Text(
        text = title,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp)
            .semantics { heading() },
    )
}

/** The avatar that anchors the profile menu, inside its glass circle. */
@Composable
private fun TopBarProfileMenu(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    activeProfile: Profile?,
    onRequestsClick: (() -> Unit)?,
    onWatchPartyClick: (() -> Unit)?,
    onSettingsClick: () -> Unit,
    onSwitchProfileClick: () -> Unit,
    onChangeAccountClick: () -> Unit,
    onSignOutClick: (removeServer: Boolean) -> Unit,
) {
    Box {
        TopBarIconButton(onClick = { onExpandedChange(true) }, width = TopBarGlassHeight) {
            if (activeProfile != null) {
                ProfileAvatar(
                    avatar = activeProfile.avatarRef(),
                    name = activeProfile.name,
                    size = TopBarAvatarSize,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(TopBarAvatarSize)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Person,
                        contentDescription = stringResource(CommonR.string.topBar_accountMenu),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        ProfileMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) },
            onRequestsClick = onRequestsClick,
            onWatchPartyClick = onWatchPartyClick,
            onSettingsClick = onSettingsClick,
            onSwitchProfileClick = onSwitchProfileClick,
            onChangeAccountClick = onChangeAccountClick,
            onSignOutClick = onSignOutClick,
            activeProfile = activeProfile,
        )
    }
}

/**
 * State and actions for the header's remote-control button, which every tab
 * header shows beside search.
 */
@Immutable
class TopBarRemoteControl(
    /** True while this phone is controlling a TV. */
    val isActive: Boolean,
    /** "Connected to Living Room" while it is; heads the menu so it says which TV Play goes to. */
    val status: String?,
    /** Opens the remote, or the TV picker when nothing is connected. */
    val onOpen: () -> Unit,
    val onChooseTv: () -> Unit,
    val onDisconnect: () -> Unit,
    /** Opens the rooms picker. Null while nothing plays. */
    val onRooms: (() -> Unit)? = null,
)

/**
 * Mirrors Apple's SiloControlModeButton: chrome-free at rest, a filled disc
 * while controlling a TV. In that state it opens a menu instead of jumping
 * straight to the remote.
 */
@Composable
private fun TopBarRemoteControlButton(remoteControl: TopBarRemoteControl) {
    Box {
        var menuExpanded by remember { mutableStateOf(false) }
        TopBarIconButton(
            onClick = {
                if (remoteControl.isActive) menuExpanded = true else remoteControl.onOpen()
            },
            isActive = remoteControl.isActive,
            modifier = Modifier.semantics { remoteControl.status?.let { stateDescription = it } },
        ) {
            Icon(
                imageVector = TvRemoteIcon,
                contentDescription = stringResource(CommonR.string.topBar_remote_title),
            )
        }
        SiloDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            remoteControl.status?.let { SiloMenuHeader(title = it) }
            SiloDropdownMenuItem(
                text = { Text(stringResource(CommonR.string.topBar_remote_title)) },
                onClick = {
                    menuExpanded = false
                    remoteControl.onOpen()
                },
            )
            remoteControl.onRooms?.let { openRooms ->
                SiloDropdownMenuItem(
                    text = { Text(stringResource(CommonR.string.remote_devices_title)) },
                    onClick = {
                        menuExpanded = false
                        openRooms()
                    },
                )
            }
            SiloDropdownMenuItem(
                text = { Text(stringResource(CommonR.string.topBar_remote_chooseTv)) },
                onClick = {
                    menuExpanded = false
                    remoteControl.onChooseTv()
                },
            )
            SiloMenuDivider()
            SiloDropdownMenuItem(
                text = {
                    Text(
                        stringResource(CommonR.string.topBar_remote_turnOff),
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = {
                    menuExpanded = false
                    remoteControl.onDisconnect()
                },
            )
        }
    }
}

/** One button in its own circle of glass, over artwork or a page without the shared header. */
@Composable
internal fun TopBarGlassButton(
    glass: HazeState?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isActive: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier) {
        SiloGlassCapsule(glass, Modifier.matchParentSize())
        TopBarIconButton(onClick, enabled = enabled, isActive = isActive, width = TopBarGlassHeight, content = content)
    }
}

/** A capsule of the header's glass around [content]. */
@Composable
private fun TopBarGlassPill(
    glass: HazeState?,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Box(modifier) {
        SiloGlassCapsule(glass, Modifier.matchParentSize())
        Row(verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/**
 * iOS `siloRootToolbar`: [pageAction], search and the remote in one pill, then
 * the profile menu. [remoteControl] is required so no tab shows search without
 * the remote. The glass shows the content registered on [glass], which must not
 * contain this header.
 */
@Composable
fun TabTopBarActions(
    glass: HazeState?,
    activeProfile: Profile?,
    remoteControl: TopBarRemoteControl,
    onSearchClick: () -> Unit,
    onRequestsClick: (() -> Unit)?,
    onWatchPartyClick: (() -> Unit)?,
    onSettingsClick: () -> Unit,
    onSwitchProfileClick: () -> Unit,
    onChangeAccountClick: () -> Unit,
    onSignOutClick: (removeServer: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    pageAction: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(TopBarActionSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TopBarGlassPill(glass) {
            pageAction?.invoke()
            TopBarIconButton(onClick = onSearchClick) {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = stringResource(CommonR.string.topBar_search),
                )
            }
            TopBarRemoteControlButton(remoteControl)
        }
        var profileMenuOpen by rememberSaveable { mutableStateOf(false) }
        // The menu opens over the circle, and its rounded corner would leave an edge of it showing.
        TopBarGlassPill(glass, Modifier.graphicsLayer { alpha = if (profileMenuOpen) 0f else 1f }) {
            TopBarProfileMenu(
                expanded = profileMenuOpen,
                onExpandedChange = { profileMenuOpen = it },
                activeProfile = activeProfile,
                onRequestsClick = onRequestsClick,
                onWatchPartyClick = onWatchPartyClick,
                onSettingsClick = onSettingsClick,
                onSwitchProfileClick = onSwitchProfileClick,
                onChangeAccountClick = onChangeAccountClick,
                onSignOutClick = onSignOutClick,
            )
        }
    }
}

private val TopBarAvatarSize = 30.dp

// iOS `siloGlass(tint: black 0.08)`: a light blur with a faint dark wash.
private val TopBarGlassTint = Color.Black.copy(alpha = 0.08f)
private val TopBarGlassBlurRadius = 20.dp
// Below API 31 Haze cannot blur; a heavier flat wash keeps the header
// legible over scrolled content.
private val TopBarGlassFallback = Color(0xFF0A0A0A).copy(alpha = 0.86f)

/**
 * The header glass shared by every tab bar: content registered on [state]
 * via `hazeSource` is blurred and lightly tinted beneath this node. With
 * [progressive] the glass feathers out along its bottom edge. Over an
 * empty top runway the blur is invisible, so pinned bars only "turn on" once
 * content slides beneath — iOS's scroll-edge effect for free. [TabHeaderGlass]
 * fades it with scroll and shortens it with the header.
 */
fun Modifier.topBarGlass(state: HazeState, progressive: Boolean = false): Modifier =
    hazeBlur(
        input = HazeInput.Sources(state),
        style = if (progressive) ProgressiveTopBarGlassStyle else TopBarGlassStyle,
    )

private const val ProgressiveGlassSolidFraction = 0.78f

// Haze compares styles by identity, so each is built once.
private val TopBarGlassStyle = HazeBlurStyle {
    blurRadius(TopBarGlassBlurRadius)
    noiseFactor(0f)
    colorEffects(listOf(HazeColorEffect.tint(TopBarGlassTint)))
    fallbackColorEffect(HazeColorEffect.tint(TopBarGlassFallback))
}

// Solid for the top ~80% of the bar, then feathering to clear so content
// dissolves into the header instead of meeting a hard edge (iOS scroll-edge
// effect for a taller chrome that carries a pinned selector row).
private val ProgressiveTopBarGlassStyle = TopBarGlassStyle.then {
    mask(
        Brush.verticalGradient(
            0f to Color.Black,
            ProgressiveGlassSolidFraction to Color.Black,
            1f to Color.Transparent,
        ),
    )
}

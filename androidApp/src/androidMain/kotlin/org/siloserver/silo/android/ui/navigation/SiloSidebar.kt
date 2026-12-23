package org.siloserver.silo.android.ui.navigation

import android.content.Context
import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuOpen
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.GlassPanelScrim
import org.siloserver.silo.android.ui.components.SiloGlassCapsule
import org.siloserver.silo.android.ui.components.SiloWordmark
import org.siloserver.silo.android.ui.screens.libraries.libraryIcon
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.ui.rememberViewerAccessKey
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.model.navigation.isAudiobookLikeLibraryType
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.port.canServeCache

/** Where a window shows the app's tabs. */
internal enum class TabNavigation {
    /** The floating bar at the bottom: phones either way up, folded foldables, narrow split windows. */
    BottomBar,

    /** Icons down the start edge, which open the sidebar over the page: portrait tablets, open foldables. */
    Rail,

    /** The sidebar beside the page, which collapses to the rail: landscape tablets. */
    Sidebar,
    ;

    companion object {
        fun of(widthDp: Int, smallestWidthDp: Int): TabNavigation = when {
            widthDp < 600 || smallestWidthDp < 600 -> BottomBar
            widthDp < 1000 -> Rail
            else -> Sidebar
        }
    }
}

/**
 * The tablet sidebar, as on iPad: the tabs, every library the profile can open,
 * then Downloads, Search and Requests. One for all of a window's widths, so a
 * rotation or a fold keeps the libraries and the open one.
 *
 * It is drawn once, behind the pages ([SiloSidebar]). A page inside a tab
 * leaves [width] clear at its start edge, so the sidebar stays put while pages
 * fade between tabs. A title covers the whole window, and closing it by a pull
 * uncovers the page and the sidebar together.
 */
@Stable
internal class SidebarState(private val prefs: SharedPreferences) {
    var navigation by mutableStateOf(TabNavigation.BottomBar)

    /** Whether this window has the sidebar or the rail, rather than the bottom bar. */
    val isShown: Boolean get() = navigation != TabNavigation.BottomBar

    private val keptOpen by lazy { mutableStateOf(prefs.getBoolean(OPEN_KEY, true)) }

    /** The sidebar beside the page. Kept on this device; a narrower window has only the rail there. */
    val isOpen: Boolean get() = navigation == TabNavigation.Sidebar && keptOpen.value

    /** The sidebar over the page, opened from a narrower window's rail. */
    var isOpenOverPage by mutableStateOf(false)
        private set

    var libraries by mutableStateOf<List<UserLibrary>>(emptyList())

    /** The library the Libraries tab shows, once it knows. */
    var openLibraryId by mutableStateOf<Int?>(null)

    /** A library chosen here, for the Libraries tab to open and clear. */
    var requestedLibraryId by mutableStateOf<Int?>(null)

    private val reselectionEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val reselections: Flow<Unit> = reselectionEvents

    fun reselect() {
        reselectionEvents.tryEmit(Unit)
    }

    fun toggle() {
        if (navigation == TabNavigation.Sidebar) {
            keptOpen.value = !isOpen
            prefs.edit { putBoolean(OPEN_KEY, isOpen) }
        } else {
            isOpenOverPage = !isOpenOverPage
        }
    }

    fun closeOverPage() {
        isOpenOverPage = false
    }

    /** Another person's libraries are gone at once, before the new list is read. */
    fun forgetLibraries() {
        libraries = emptyList()
        openLibraryId = null
        requestedLibraryId = null
    }

    private companion object {
        const val OPEN_KEY = "open"
    }
}

internal val LocalSidebar = staticCompositionLocalOf<SidebarState?> { null }

/** The system's inset at the start edge, which the sidebar takes up for the page beside it. */
@Composable
internal fun sidebarInset(): WindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Start)

/** The start edge a page leaves clear for the sidebar or rail, with the system insets under it. */
@Composable
internal fun SidebarState.width(): State<Dp> {
    val inset = sidebarInset().asPaddingValues()
        .calculateStartPadding(LocalLayoutDirection.current)
    return animateDpAsState(inset + if (isOpen) SidebarWidth else RailWidth, tween(SidebarMotionMs), label = "sidebarWidth")
}

/** [awaitAccountChange] returns once no other account is being opened (see [LocalAccountIsChanging]). */
@Composable
internal fun rememberSidebar(awaitAccountChange: suspend () -> Unit): SidebarState {
    val context = LocalContext.current
    val sidebar = remember(context) { SidebarState(context.getSharedPreferences("sidebar", Context.MODE_PRIVATE)) }
    val configuration = LocalConfiguration.current
    sidebar.navigation = TabNavigation.of(configuration.screenWidthDp, configuration.smallestScreenWidthDp)
    KeepLibrariesCurrent(sidebar, awaitAccountChange)
    return sidebar
}

/** Reads the profile's libraries, and again when its access, its hidden libraries or the app's return may have changed them. */
@Composable
private fun KeepLibrariesCurrent(sidebar: SidebarState, awaitAccountChange: suspend () -> Unit) {
    val repository: PersonalDataRepository = koinInject()
    val serverRegistry: ServerRegistry = koinInject()
    val accessChanges: AccessChangeSignals = koinInject()
    val settings: PlayerSettingsStore = koinInject()
    val activeEntry by serverRegistry.activeEntry.collectAsState()
    val person = activeEntry?.let { Triple(it.id, it.accountId, it.profileId) }
    LaunchedEffect(sidebar, person) { sidebar.forgetLibraries() }
    if (!sidebar.isShown) return
    val accessKey = rememberViewerAccessKey(accessChanges)
    val hiddenRevision by repository.hiddenLibrariesRevision.collectAsState()
    val showAudiobooks by settings.showAudiobooksFlow.collectAsState(initial = true)
    var returns by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        returns++
        onPauseOrDispose {}
    }
    LaunchedEffect(sidebar, person, accessKey, hiddenRevision, showAudiobooks, returns) {
        // An account opens on the profile it had last, before the one it was
        // opened for is chosen, and the last account's page is still showing.
        awaitAccountChange()
        if (serverRegistry.activeEntry.value?.profileId.isNullOrBlank()) return@LaunchedEffect
        // A failed read keeps the list it had, unless the server refused it;
        // the repository already falls back to the profile's own cached list.
        val result = repository.listUserLibraries()
        if (result is ApiResult.Success) {
            sidebar.libraries = result.data
                .filter { showAudiobooks || !isAudiobookLikeLibraryType(it.type) }
                .sortedBy { it.sortOrder }
        } else if (!result.canServeCache()) {
            sidebar.libraries = emptyList()
        }
    }
}

/** What a sidebar or rail row opens. */
@Immutable
private sealed interface SidebarDestination {
    data class OfTab(val tab: Tab) : SidebarDestination
    data class OfLibrary(val id: Int) : SidebarDestination
    data object Search : SidebarDestination
    data object Requests : SidebarDestination
}

/** Opens sidebar rows. Like the tab bar, a tab comes back with the page left open in it. */
private class SidebarNavigator(
    private val sidebar: SidebarState,
    private val navController: NavHostController,
    private val switchTab: (String) -> Unit,
    private val accountIsChanging: () -> Boolean,
) {
    // The sidebar can still be tapped while it fades out after a sign-out, and
    // while another account opens. Like the tab bar, it ignores both.
    private fun takesTaps() =
        !accountIsChanging() && navController.currentBackStackEntry?.let(navController::tabOfPage) != null

    fun toggle() {
        if (takesTaps()) sidebar.toggle()
    }

    fun open(destination: SidebarDestination) {
        if (!takesTaps()) return
        sidebar.closeOverPage()
        when (destination) {
            is SidebarDestination.OfTab -> openTab(destination.tab)
            is SidebarDestination.OfLibrary -> openLibrary(destination.id)
            SidebarDestination.Search -> openPage(Route.Search().route, Route.Search.ROUTE)
            SidebarDestination.Requests -> openPage(Route.Requests.route, Route.Requests.route)
        }
    }

    private fun openTab(tab: Tab) {
        val route = navController.currentDestination?.route
        when {
            route == tab.route -> sidebar.reselect()
            navController.topMostTabRoute() == tab.route -> if (!closeSearchAndRequests()) openFirstPage(tab)
            else -> {
                switchTab(tab.route)
                closeSearchAndRequests()
            }
        }
    }

    private fun openLibrary(id: Int) {
        if (id == sidebar.openLibraryId) return openTab(Tab.Libraries)
        sidebar.requestedLibraryId = id
        openTab(Tab.Libraries)
        // What the tab kept belongs to the library it showed.
        openFirstPage(Tab.Libraries)
    }

    private fun openPage(route: String, pattern: String) {
        if (navController.currentDestination?.route == pattern) return
        closeSearchAndRequests()
        navController.navigate(route) { launchSingleTop = true }
    }

    /**
     * Search and Requests have rows of their own, so a tab does not show them:
     * closes them, with what was opened from them, back to the page the tab had
     * open. False when the tab has neither.
     */
    private fun closeSearchAndRequests(): Boolean {
        val pages = navController.entriesOnStack().takeLastWhile { it.destination.route?.let(::tabForRoute) == null }
        val first = pages.firstOrNull { it.destination.route == Route.Search.ROUTE || isRequestsRoute(it.destination.route) }
            ?: return false
        while (first in navController.entriesOnStack()) {
            if (!navController.popBackStack()) break
        }
        return true
    }

    private fun openFirstPage(tab: Tab) {
        navController.popBackStack(tab.route, inclusive = false)
    }
}

/**
 * The sidebar or rail at the window's start edge, behind the pages. [page] is
 * the page on top. While a title covers the window the sidebar still draws,
 * for a pull that uncovers it, but takes no focus and is not read out.
 */
@Composable
internal fun BoxScope.SiloSidebar(sidebar: SidebarState, navController: NavHostController, page: NavBackStackEntry?) {
    // Waiting for the first page makes the sidebar appear with it, without a fade of its own.
    if (page == null) return
    // The page the sidebar stands beside, which a title can cover together with it.
    val beside = remember(page) { navController.entriesOnStack().lastOrNull { navController.tabOfPage(it) != null } }
    val covered = beside?.id != page.id
    val width by sidebar.width()
    AnimatedVisibility(
        // Sign-in and Who's Watching draw over a backdrop of their own, which this would cover.
        visible = beside != null && page.destination.route !in MarqueeRoutes,
        enter = fadeIn(tween(PageFadeDurationMs)),
        exit = fadeOut(tween(PageFadeDurationMs)),
        modifier = Modifier.align(Alignment.CenterStart).zIndex(-1f),
    ) {
        SidebarSurface(
            modifier = Modifier.width(width).then(if (covered) Modifier.clearAndSetSemantics {} else Modifier),
            takesFocus = !covered,
        ) {
            val selected = selectedDestination(sidebar, navController, beside)
            if (sidebar.isOpen) {
                SidebarContent(sidebar, navController, selected)
            } else {
                RailContent(sidebar, navController, selected)
            }
        }
    }
}

/** The pages while the sidebar lies over them: TalkBack stays in the sidebar, and [SidebarOverPage] holds the keyboard. */
internal fun Modifier.coveredBySidebar(sidebar: SidebarState): Modifier =
    if (sidebar.isShown && sidebar.isOpenOverPage) {
        clearAndSetSemantics {}
    } else {
        this
    }

/** The sidebar over the page, with the rest of the window dimmed. A tap there, Back or a choice closes it. */
@Composable
internal fun BoxScope.SidebarOverPage(
    sidebar: SidebarState,
    navController: NavHostController,
    page: NavBackStackEntry?,
    /** The pages, which the sidebar's glass shows. */
    glass: HazeState,
) {
    LaunchedEffect(page?.id, sidebar.navigation) { sidebar.closeOverPage() }
    BackHandler(enabled = sidebar.isOpenOverPage) { sidebar.closeOverPage() }
    AnimatedVisibility(
        visible = sidebar.isOpenOverPage,
        enter = fadeIn(tween(SidebarMotionMs)),
        exit = fadeOut(tween(SidebarMotionMs)),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.5f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = stringResource(CommonR.string.shell_sidebar_close),
                    onClick = sidebar::closeOverPage,
                ),
        )
    }
    val towardStart = if (LocalLayoutDirection.current == LayoutDirection.Rtl) 1 else -1
    AnimatedVisibility(
        visible = sidebar.isOpenOverPage,
        enter = slideInHorizontally(tween(SidebarMotionMs)) { it * towardStart },
        exit = slideOutHorizontally(tween(SidebarMotionMs)) { it * towardStart },
        modifier = Modifier.align(Alignment.CenterStart),
    ) {
        val closeButton = remember { FocusRequester() }
        // For a keyboard. Under touch the button takes no focus, and nothing changes.
        LaunchedEffect(closeButton) { closeButton.requestFocus() }
        SidebarSurface(
            // Closing ends the hold: the rows leave the window with it.
            Modifier.focusProperties { onExit = { if (sidebar.isOpenOverPage) cancelFocusChange() } },
            glass = glass,
        ) {
            SidebarContent(sidebar, navController, selectedDestination(sidebar, navController, page), closeButton)
        }
    }
}

/** The row of [page], the page inside a tab beside the sidebar. */
private fun selectedDestination(sidebar: SidebarState, navController: NavHostController, page: NavBackStackEntry?): SidebarDestination? {
    val route = page?.destination?.route
    val tab = page?.let(navController::tabOfPage)
    val library = (sidebar.requestedLibraryId ?: sidebar.openLibraryId)?.takeIf { id -> sidebar.libraries.any { it.id == id } }
    return when {
        route == Route.Search.ROUTE -> SidebarDestination.Search
        isRequestsRoute(route) -> SidebarDestination.Requests
        tab == Tab.Libraries && library != null -> SidebarDestination.OfLibrary(library)
        else -> tab?.let(SidebarDestination::OfTab)
    }
}

@Composable
private fun SidebarSurface(
    modifier: Modifier = Modifier,
    takesFocus: Boolean = true,
    /** What the glass shows when the sidebar lies over the page. Beside it there is nothing behind to show. */
    glass: HazeState? = null,
    content: @Composable () -> Unit,
) {
    Box(
        modifier
            .fillMaxHeight()
            .then(if (glass == null) Modifier.background(MaterialTheme.colorScheme.surfaceContainer) else Modifier)
            .clipToBounds()
            // Read as one group, not row by row with the page beside it.
            .semantics { isTraversalGroup = true }
            // A tap between the rows does not reach what is behind.
            .pointerInput(Unit) {},
    ) {
        if (glass != null) {
            SiloGlassCapsule(glass, Modifier.matchParentSize(), cornerRadius = SidebarGlassCorner)
            Box(Modifier.matchParentSize().background(GlassPanelScrim))
        }
        Box(
            Modifier
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical),
                )
                .focusProperties { onEnter = { if (!takesFocus) cancelFocusChange() } }
                .focusGroup(),
        ) { content() }
        VerticalDivider(Modifier.align(Alignment.CenterEnd), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
    }
}

@Composable
private fun SidebarContent(
    sidebar: SidebarState,
    navController: NavHostController,
    selected: SidebarDestination?,
    closeButton: FocusRequester = remember { FocusRequester() },
) {
    val navigator = rememberSidebarNavigator(sidebar, navController)
    val requestsEnabled by koinInject<RequestsFeatureStore>().isEnabled.collectAsState()
    // At its full width from the start, so it is uncovered rather than squeezed while the sidebar opens.
    Column(Modifier.fillMaxHeight().wrapContentWidth(Alignment.Start, unbounded = true).width(SidebarWidth)) {
        Row(Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = navigator::toggle, modifier = Modifier.focusRequester(closeButton)) {
                Icon(
                    Icons.AutoMirrored.Rounded.MenuOpen,
                    contentDescription = stringResource(CommonR.string.shell_sidebar_close),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            SiloWordmark(Modifier.padding(start = 8.dp), width = 68.dp)
        }
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .selectableGroup()
                .padding(start = 12.dp, top = 4.dp, end = 12.dp, bottom = 16.dp),
        ) {
            @Composable
            fun Item(destination: SidebarDestination, label: String, icon: ImageVector, iconSize: Dp = SidebarIconSize) =
                SidebarRow(label, icon, iconSize, selected == destination) { navigator.open(destination) }

            for (tab in Tab.entries - Tab.Downloads) {
                Item(SidebarDestination.OfTab(tab), stringResource(tab.labelRes), tab.icon, tab.sidebarIconSize)
            }
            if (sidebar.libraries.isNotEmpty()) {
                SidebarHeading(stringResource(CommonR.string.shell_sidebar_section_libraries))
                sidebar.libraries.forEach { library ->
                    Item(SidebarDestination.OfLibrary(library.id), library.name, libraryIcon(library.type))
                }
            }
            SidebarHeading(stringResource(CommonR.string.shell_sidebar_section_discover))
            Item(SidebarDestination.OfTab(Tab.Downloads), stringResource(Tab.Downloads.labelRes), Tab.Downloads.icon, Tab.Downloads.sidebarIconSize)
            Item(SidebarDestination.Search, stringResource(CommonR.string.topBar_search), Icons.Outlined.Search)
            if (requestsEnabled) {
                Item(SidebarDestination.Requests, stringResource(CommonR.string.menu_requests), Icons.Outlined.AddCircleOutline)
            }
        }
    }
}

@Composable
private fun RailContent(sidebar: SidebarState, navController: NavHostController, selected: SidebarDestination?) {
    val navigator = rememberSidebarNavigator(sidebar, navController)
    val requestsEnabled by koinInject<RequestsFeatureStore>().isEnabled.collectAsState()
    Column(Modifier.width(RailWidth).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(onClick = navigator::toggle, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)) {
            Icon(
                Icons.Rounded.Menu,
                contentDescription = stringResource(CommonR.string.shell_sidebar_open),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .selectableGroup()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // The rail has no library rows: Libraries stands for the one open.
            val selectedInRail = if (selected is SidebarDestination.OfLibrary) SidebarDestination.OfTab(Tab.Libraries) else selected

            @Composable
            fun Item(destination: SidebarDestination, label: String, icon: ImageVector, iconSize: Dp = SidebarIconSize) =
                RailItem(label, icon, iconSize, selectedInRail == destination) { navigator.open(destination) }

            for (tab in Tab.entries) {
                Item(SidebarDestination.OfTab(tab), stringResource(tab.labelRes), tab.icon, tab.sidebarIconSize)
            }
            Item(SidebarDestination.Search, stringResource(CommonR.string.topBar_search), Icons.Outlined.Search)
            if (requestsEnabled) {
                Item(SidebarDestination.Requests, stringResource(CommonR.string.menu_requests), Icons.Outlined.AddCircleOutline)
            }
        }
    }
}

@Composable
private fun rememberSidebarNavigator(sidebar: SidebarState, navController: NavHostController): SidebarNavigator {
    val switchTab = LocalTabSwitch.current
    val accountIsChanging = LocalAccountIsChanging.current
    return remember(sidebar, navController, switchTab, accountIsChanging) {
        SidebarNavigator(sidebar, navController, switchTab, accountIsChanging)
    }
}

@Composable
private fun SidebarHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 12.dp, top = 20.dp, bottom = 6.dp).semantics { heading() },
    )
}

@Composable
private fun SidebarRow(label: String, icon: ImageVector, iconSize: Dp, selected: Boolean, onClick: () -> Unit) {
    val tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (selected) 1f else 0.86f)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            // A neutral capsule marks the open row, as on iPad.
            .background(if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f) else Color.Transparent)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(SidebarIconSize).requiredSize(iconSize))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = tint,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun RailItem(label: String, icon: ImageVector, iconSize: Dp, selected: Boolean, onClick: () -> Unit) {
    val tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (selected) 1f else 0.76f)
    Column(
        modifier = Modifier
            .width(RailWidth)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(width = 56.dp, height = 30.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(if (selected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f) else Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(SidebarIconSize).requiredSize(iconSize))
        }
        // Shrinks rather than breaking a word, like the tab bar's labels.
        BasicText(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                color = tint,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            autoSize = TextAutoSize.StepBased(minFontSize = 6.sp, maxFontSize = 11.sp, stepSize = 0.5.sp),
        )
    }
}

private val SidebarIconSize = 22.dp
// The tab symbols fill less of their frame; the tab bar's sizes keep their proportions.
private val Tab.sidebarIconSize: Dp get() = iconSize * 0.8f
// Square, as on iPad. The glass shader divides by its radius, so it cannot be 0.
private val SidebarGlassCorner = 1.dp
private val SidebarWidth = 280.dp
private val RailWidth = 84.dp
private const val SidebarMotionMs = 220

package org.siloserver.silo.android.ui.navigation

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.navigation.FloatingWindow
import androidx.navigation.NamedNavArgument
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.ui.components.LocalTabHeaderCollapse
import org.siloserver.silo.android.ui.components.TabHeaderCollapse
import org.siloserver.silo.android.ui.components.rememberTabHeaderCollapse
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookMiniPlayer
import org.siloserver.silo.android.ui.screens.audiobook.LocalAudiobookSession
import org.siloserver.silo.android.ui.screens.cast.SiloCastMiniBar
import org.siloserver.silo.android.ui.screens.cast.rememberSiloCastArtwork
import org.siloserver.silo.android.ui.screens.cast.showsMiniBar

/**
 * Pages that open inside a tab and keep its bar, as pages pushed in a tab do
 * on iPhone. Title, box set and request pages are not here: they cover the
 * whole window there, and so does whatever opens from them. Neither are the
 * saved accounts, where removing the open one leaves the tabs without a profile.
 */
private val PagesInsideTabs: Set<String> = setOf(
    Route.Search.ROUTE,
    Route.Settings.route,
    Route.SettingsGeneral.route,
    Route.SettingsInterface.route,
    Route.SettingsPlayback.route,
    Route.SettingsPlaybackAdvanced.route,
    Route.SettingsSubtitles.route,
    Route.SettingsDownloads.route,
    Route.SettingsAccountServer.route,
    Route.SettingsExternalSignIn.route,
    Route.SettingsSupportAbout.route,
    Route.SettingsAcknowledgements.route,
    Route.SettingsNotifications.route,
    Route.SettingsProfileSelection.route,
    Route.Diagnostics.route,
    Route.DiagnosticsReport.ROUTE,
    Route.Inbox.route,
    Route.Requests.route,
    Route.MyRequests.route,
    Route.RequestDiscoverRow.ROUTE,
    Route.Browse.ROUTE,
    Route.SectionBrowse.ROUTE,
    Route.Collections.route,
    Route.CollectionDetail.ROUTE,
    Route.PersonDetail.ROUTE,
    Route.PersonalLists.route,
    Route.Favorites.route,
    Route.Watchlist.route,
    Route.History.route,
    Route.WatchPartyHub.ROUTE,
)

/** The tab a page belongs to, given the [routes] from the bottom of the stack up to it. Null when it covers the tabs. */
internal fun tabOfPage(routes: List<String?>): Tab? {
    val tabIndex = routes.indexOfLast { it != null && tabForRoute(it) != null }
    if (tabIndex < 0 || routes.drop(tabIndex + 1).any { it !in PagesInsideTabs }) return null
    return routes[tabIndex]?.let(::tabForRoute)
}

/** The tab whose bar [entry] shows, or null when it shows none. A dialog, such as the TV remote, has none of its own. */
internal fun NavHostController.tabOfPage(entry: NavBackStackEntry): Tab? {
    val pages = entriesOnStack().filter { it.destination !is FloatingWindow }
    val index = pages.indexOfFirst { it.id == entry.id }
    return if (index < 0) null else tabOfPage(pages.take(index + 1).map { it.destination.route })
}

/** Whether the page [above] opened from [below] and both show the same tab bar. [above] may have closed already. */
internal fun NavHostController.sharesTabBar(below: NavBackStackEntry, above: NavBackStackEntry): Boolean =
    above.destination.route in PagesInsideTabs && tabOfPage(below) != null

/** A destination that opens inside a tab: it keeps the tab bar unless something below it already covers the tabs. */
internal fun NavGraphBuilder.tabPage(
    navController: NavHostController,
    route: String,
    arguments: List<NamedNavArgument> = emptyList(),
    content: @Composable AnimatedContentScope.(NavBackStackEntry) -> Unit,
) = composable(route, arguments) { entry -> PageInTab(navController, entry) { content(entry) } }

@Composable
internal fun PageInTab(
    navController: NavHostController,
    entry: NavBackStackEntry,
    /** For the page as the viewer sees it, with its bar but without the sidebar's strip. */
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    // Kept for the page's life: it still draws while it leaves the stack.
    val tab = remember(entry.id) { navController.tabOfPage(entry) }
    if (tab == null) return Box(modifier) { content() }
    // The page is what the bar's glass shows. Its background is part of it, so
    // the glass never samples a gap.
    val hazeState = rememberHazeState()
    PhoneTabScaffold(navController, entry, tab, hazeState, modifier) {
        Box(Modifier.fillMaxSize().hazeSource(hazeState).background(MaterialTheme.colorScheme.background)) { content() }
    }
}

/** Whether [entry] is the page that is open, not one that is fading out or waiting below. */
internal fun NavHostController.isOpen(entry: NavBackStackEntry): Boolean = currentBackStackEntry?.id == entry.id

/**
 * A page of the phone shell with the floating tab bar over its lower edge. The
 * bar carries the now-playing card: Remote Control, or else the audiobook. In a
 * window with the tablet sidebar ([LocalSidebar]) the page leaves its strip
 * clear instead, and only the card floats over it.
 *
 * Every page draws its own bar, so a title pulled down to close uncovers the
 * page below complete with its bar. A page still takes taps while it fades out.
 * After a sign-out those would open a tab over the sign-in screen, so the bar
 * does nothing once [entry] is no longer the open page, nor while another
 * account is being opened (see [LocalAccountIsChanging]).
 *
 * Content extends edge-to-edge under the translucent bar (iOS glass tab bar)
 * and draws the source of [hazeState], which the bar's glass shows.
 * The bottom system inset is consumed here, and pages add
 * [LocalBottomChromeInset] to their scroll ends instead, so their last items
 * stay reachable.
 */
@Composable
internal fun PhoneTabScaffold(
    navController: NavHostController,
    entry: NavBackStackEntry,
    currentTab: Tab,
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    scroll: TabBarScroll = rememberTabBarScroll(),
    tabs: List<Tab> = Tab.entries,
    /** Drawn over the bar and measured with it, so it cannot cover a page's last item. */
    aboveBar: @Composable () -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
    val switchTab = LocalTabSwitch.current
    val accountIsChanging = LocalAccountIsChanging.current
    fun takesTaps() = navController.isOpen(entry) && !accountIsChanging()
    val sidebar = LocalSidebar.current?.takeIf { it.isShown }
    // One layout for both, so folding or unfolding keeps the page as it is.
    Scaffold(
        modifier = (if (sidebar != null) Modifier.leaveSidebarClear(sidebar.width()).consumeWindowInsets(sidebarInset()) else Modifier).then(modifier),
        bottomBar = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                aboveBar()
                SiloBottomNavBar(
                    currentTab = currentTab,
                    hazeState = hazeState,
                    minimizedToCurrentTab = scroll.minimized,
                    onTabSelected = { tab ->
                        when {
                            !takesTaps() -> Unit
                            tab != currentTab -> switchTab(tab.route)
                            // The minimized control only expands the capsule;
                            // the page keeps its scroll position.
                            scroll.minimized -> scroll.expand()
                            entry.destination.route == currentTab.route -> scroll.reselect()
                            else -> navController.popBackStack(currentTab.route, inclusive = false)
                        }
                    },
                    tabs = if (sidebar == null) tabs else emptyList(),
                    accessory = nowPlayingAccessory { route ->
                        if (takesTaps()) navController.navigate(route) { launchSingleTop = true }
                    },
                )
            }
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        // The chrome's live height follows the accessory as it moves inline
        // or changes hands. Scroll padding never shrinks while this page is on
        // screen, so a list resting at its end is not pulled down when the bar
        // minimizes or a now-playing bar ends (see LocalBottomChromeInset).
        // Read only through these: the bar's measured height changes every
        // frame while it moves, and reading it in composition here would
        // recompose the whole page on each of them.
        val liveChrome = remember(padding) { { padding.calculateBottomPadding() } }
        val configuration = LocalConfiguration.current
        val contentChromeInset by rememberNonShrinking(
            configuration.screenWidthDp,
            configuration.screenHeightDp,
            value = liveChrome,
        )
        CompositionLocalProvider(
            LocalBottomChromeInset provides contentChromeInset,
            LocalBottomNavScrolledToTop provides scroll.scrolledToTop,
            LocalBottomNavPageMovedItself provides scroll.pageMovedItself,
            LocalTabHeaderCollapse provides scroll.header,
            LocalTabReselections provides (sidebar?.reselections ?: scroll.reselections),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .consumeWindowInsets(padding)
                    .onSizeChanged { scroll.viewportHeight = it.height.toFloat() }
                    .nestedScroll(scroll.connection),
                content = content,
            )
        }
    }
}

/** Nothing is drawn or touched in the strip, so the sidebar behind the page shows and works there. */
private fun Modifier.leaveSidebarClear(width: State<Dp>): Modifier = layout { measurable, constraints ->
    val strip = width.value.roundToPx()
    val placeable = measurable.measure(constraints.offset(horizontal = -strip))
    layout(placeable.width + strip, placeable.height) { placeable.placeRelative(strip, 0) }
}

/** What holds the tab bar's now-playing slot. The TV remote takes the audiobook's place while it is in use. */
@Composable
private fun nowPlayingAccessory(onOpen: (route: String) -> Unit): BottomNavAccessory? {
    val siloCastController: SiloCastController = koinInject()
    val siloCastState by siloCastController.state.collectAsState()
    // Resolved here, above both cast-bar placements, so the bar keeps its
    // title and poster while it moves between them.
    val siloCastArtwork = rememberSiloCastArtwork(
        siloCastState.launch?.contentId ?: siloCastState.playbackState?.contentId,
    )
    val activeAudiobook = LocalAudiobookSession.current?.active?.collectAsState()?.value
    return when {
        siloCastState.showsMiniBar -> BottomNavAccessory(
            key = "remote-control",
        ) { inline ->
            SiloCastMiniBar(
                controller = siloCastController,
                onOpenRemote = { onOpen(Route.SiloCastRemote.route) },
                inline = inline,
                drawsCard = false,
                sharedArtwork = siloCastArtwork,
            )
        }
        activeAudiobook != null -> BottomNavAccessory(
            key = "audiobook",
        ) { inline ->
            AudiobookMiniPlayer(
                player = activeAudiobook.player,
                onOpen = { onOpen(activeAudiobook.request.resumeRoute()) },
                inline = inline,
            )
        }
        else -> null
    }
}

/**
 * Connects a page's scrolling to its tab bar.
 *
 * iOS tabBarMinimizeBehavior(.onScrollDown): scrolling a page toward its end
 * collapses the capsule to the current tab's control, and it stays collapsed
 * until the page is back at its top. One nested-scroll observer on the page
 * sees every vertical scrollable without per-screen plumbing, and only what
 * the content consumed: horizontal rows, a list already pinned at an end, and
 * layout-driven offset changes report nothing. Programmatic scrolls
 * (restoration, scroll-to-top) bypass nested scroll entirely, and
 * pull-to-refresh consumes the leftover drag at a page's top, so pages report
 * arriving at their top from their own scroll position
 * ([ReportBottomNavPageTop]) and report jumps elsewhere through
 * [LocalBottomNavPageMovedItself].
 */
@Stable
internal class TabBarScroll(
    private val tracker: BottomNavMinimizeTracker,
    /** The tab's header follows the same scrolls by its own rule. */
    val header: TabHeaderCollapse,
) {
    /**
     * Tablets and open foldables keep the full bar, as iPad does (it never
     * minimizes a bottom bar). Phones minimize in landscape too, where the bar
     * centres as on other wide windows and keeps its accessory above it. The
     * tracker still follows the page where minimizing is not allowed, so its
     * position stays true across a fold or unfold; only what the bar shows is
     * gated.
     */
    var canMinimize by mutableStateOf(true)
    private var trackedMinimized by mutableStateOf(false)
    val minimized: Boolean get() = canMinimize && trackedMinimized

    var viewportHeight: Float by tracker::viewportHeight

    private val reselectionEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val reselections: Flow<Unit> = reselectionEvents

    val connection = object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            // Compose scroll deltas are positive toward the top.
            tracker.onContentScrolled(-consumed.y)
            when {
                available.y > EdgeEpsilonPx -> tracker.onReachedTop()
                available.y < -EdgeEpsilonPx -> tracker.onReachedEnd()
            }
            trackedMinimized = tracker.minimized
            header.onContentScrolled(-consumed.y)
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            header.settle()
            return Velocity.Zero
        }
    }

    val scrolledToTop: () -> Unit = {
        tracker.onScrolledToTop()
        trackedMinimized = false
        header.expand()
    }

    val pageMovedItself: () -> Unit = tracker::onPageMovedItself

    fun expand() {
        tracker.expand()
        trackedMinimized = false
    }

    fun reselect() {
        reselectionEvents.tryEmit(Unit)
    }

    /** Other content now fills the page; see [BottomNavMinimizeTracker.onPageChanged]. */
    fun onPageChanged(startsAtTop: Boolean) {
        tracker.onPageChanged(startsAtTop)
        trackedMinimized = false
        header.expand()
    }
}

/**
 * Each page composes its own, so switching tabs or returning from a pushed page
 * starts with the bar expanded. The tracker's picture of the page (how far down
 * it is, whether it is too short to minimize) is saved with the destination,
 * alongside the page's own scroll position, so a feed restored near its end is
 * not mistaken for a short page.
 */
@Composable
internal fun rememberTabBarScroll(
    /** iPad keeps the Libraries header in place, so tablets do too. */
    pinsHeaderOnTablets: Boolean = false,
): TabBarScroll {
    val density = LocalDensity.current
    val createTracker = {
        with(density) {
            BottomNavMinimizeTracker(
                minimizeDistance = BottomNavMinimizeDistance.toPx(),
                shortPageHysteresis = BottomNavShortPageHysteresis.toPx(),
            )
        }
    }
    val tracker = rememberSaveable(saver = BottomNavMinimizeTracker.saver(createTracker)) { createTracker() }
    val canMinimize = LocalConfiguration.current.smallestScreenWidthDp < 600
    val header = rememberTabHeaderCollapse(pinned = pinsHeaderOnTablets && !canMinimize)
    val scroll = remember(tracker, header) { TabBarScroll(tracker, header) }
    scroll.canMinimize = canMinimize
    // A page starts with the complete capsule; its position estimate carries
    // over with its scroll position. A fold or unfold (the activity handles it,
    // so this page survives) also starts expanded, rather than surfacing a
    // minimize decided while the bar could not show it.
    LaunchedEffect(scroll, canMinimize) {
        scroll.expand()
        header.expand()
    }
    return scroll
}

// Content travel toward the end that minimizes the tab bar. Only the top of
// the page (or a tap on the minimized control) expands it again.
private val BottomNavMinimizeDistance: Dp = 32.dp
// A page judged too short to minimize must scroll this
// far past one viewport before it minimizes again.
private val BottomNavShortPageHysteresis: Dp = 80.dp
// Sub-pixel leftovers are rounding, not a scroll running into an edge.
private const val EdgeEpsilonPx = 0.5f

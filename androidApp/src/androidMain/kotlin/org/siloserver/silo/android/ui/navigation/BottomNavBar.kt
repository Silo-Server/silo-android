package org.siloserver.silo.android.ui.navigation

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.zIndex
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import org.siloserver.silo.android.ui.components.GlassSelection
import org.siloserver.silo.android.ui.components.SiloGlassCapsule
import org.siloserver.silo.android.ui.components.outset
import org.siloserver.silo.android.ui.components.supportsLiquidGlass
import org.siloserver.silo.common.R as CommonR

/**
 * Bottom padding for scrolling tab content: the height of the translucent
 * bottom chrome (accessory bar + nav bar + gesture inset). Tab content scrolls
 * edge-to-edge underneath the chrome (iOS glass tab bar behavior), so
 * scrollable screens add this to their bottom content padding to keep their
 * last items reachable above it. Zero outside the tab scaffold.
 *
 * It never shrinks while the tab is on screen (see [rememberNonShrinking]):
 * the chrome gets shorter as the bar minimizes with its accessory inline, or
 * when a now-playing bar ends, and shrinking the padding then would pull a
 * list resting at its end downward.
 */
val LocalBottomChromeInset = compositionLocalOf { 0.dp }

/**
 * Tell the tab shell that the page moved itself to its top without a user
 * scroll (scroll-to-top on reselect), so the minimized tab bar expands as it
 * does when the user scrolls there. A no-op outside the tab scaffold.
 */
val LocalBottomNavScrolledToTop = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Tell the tab shell that the page is about to move itself somewhere other
 * than its top (a jump to a day or a letter), so the shell stops trusting the
 * position it has followed until the page is next at its top. A no-op outside
 * the tab scaffold.
 */
val LocalBottomNavPageMovedItself = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * Reports to the tab shell when [state], a tab page's vertical scrollable,
 * arrives at its top, from the scrollable's own position. The shell's
 * nested-scroll observer cannot see this on its own: pull-to-refresh consumes
 * the leftover drag at the top, and programmatic scrolls bypass nested scroll.
 *
 * Only arrivals are reported. The value at first composition is skipped: a
 * restored list reads as at its top until it is first measured.
 */
@Composable
fun ReportBottomNavPageTop(state: ScrollableState) {
    val scrolledToTop = LocalBottomNavScrolledToTop.current
    LaunchedEffect(state, scrolledToTop) {
        snapshotFlow { state.canScrollBackward }
            .drop(1)
            .collect { canScrollBackward -> if (!canScrollBackward) scrolledToTop() }
    }
}

/** Taps on the tab already on screen; the page answers them with [OnTabReselected]. */
val LocalTabReselections = staticCompositionLocalOf<Flow<Unit>> { emptyFlow() }

/** Runs [scrollToTop] each time the viewer taps the tab they are already on. */
@Composable
fun OnTabReselected(scrollToTop: suspend () -> Unit) {
    val reselections = LocalTabReselections.current
    val currentScrollToTop by rememberUpdatedState(scrollToTop)
    LaunchedEffect(reselections) {
        // Latest, because a drag that interrupts the scroll cancels only that
        // scroll here; a plain collect would stop listening for good.
        reselections.collectLatest { currentScrollToTop() }
    }
}

/**
 * Bottom navigation tabs for the main scaffold.
 */
enum class Tab(
    val route: String,
    @StringRes val labelRes: Int,
    val icon: ImageVector,
    /** The drawn symbol's size varies inside its 24dp frame; these match the iOS symbols' sizes. */
    internal val iconSize: Dp,
) {
    Home(Route.Home.route, CommonR.string.tab_home, Icons.Rounded.Home, 34.dp),
    Libraries(Route.Libraries.route, CommonR.string.shell_tab_libraries, LibraryStackIcon, 28.dp),
    ForYou(Route.Recommendations.route, CommonR.string.topBar_forYou, Icons.Rounded.AutoAwesome, 28.dp),
    Calendar(Route.Calendar.route, CommonR.string.topBar_calendar, Icons.Rounded.CalendarMonth, 28.dp),
    Downloads(Route.Downloads.route, CommonR.string.tab_downloads, Icons.Rounded.DownloadForOffline, 28.dp),
}

/** Stacked cards, like the iOS Libraries tab. */
private val LibraryStackIcon: ImageVector
    get() = ImageVector.Builder("LibraryStack", 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(7.1f, 2f); horizontalLineTo(16.9f); arcToRelative(0.7f, 0.7f, 0f, false, true, 0f, 1.4f)
            horizontalLineTo(7.1f); arcToRelative(0.7f, 0.7f, 0f, false, true, 0f, -1.4f); close()
            moveTo(5f, 4.7f); horizontalLineTo(19f); arcToRelative(0.7f, 0.7f, 0f, false, true, 0f, 1.4f)
            horizontalLineTo(5f); arcToRelative(0.7f, 0.7f, 0f, false, true, 0f, -1.4f); close()
            moveTo(4.4f, 7.4f); horizontalLineTo(19.6f); arcToRelative(2.6f, 2.6f, 0f, false, true, 2.6f, 2.6f)
            verticalLineTo(19.8f); arcToRelative(2.6f, 2.6f, 0f, false, true, -2.6f, 2.6f)
            horizontalLineTo(4.4f); arcToRelative(2.6f, 2.6f, 0f, false, true, -2.6f, -2.6f)
            verticalLineTo(10f); arcToRelative(2.6f, 2.6f, 0f, false, true, 2.6f, -2.6f); close()
        }
    }.build()

/**
 * The tab destination sitting lowest on the back stack — the anchor tab
 * switching pops to.
 *
 * Derived from the live stack rather than remembered: `MainScreen` is composed
 * per tab destination, so a remembered anchor gave every tab its own copy, and
 * the graph's declared start destination keeps naming a tab even after that tab
 * is removed. Popping to a route that is not on the stack pops nothing, so
 * every tab tap stacked and Back walked back through previously visited tabs.
 *
 * This finds the oldest tab entry deterministically; what needs care is turning
 * it back into a route string, because `popUpTo(route)` resolves to the NEWEST
 * matching entry. The result is therefore unambiguous only while a tab route
 * appears at most once. Every path in this build that can add a tab entry keeps
 * that true: tab switching and the disappearing-tab cleanup both collapse to
 * the anchor before pushing, external tab links switch rather than push, and the
 * legacy-route aliases pop themselves inclusively before navigating, so their
 * `launchSingleTop` sees Home on top when Home sat immediately below them.
 * Duplicate tab routes are otherwise unsupported — a back stack restored from an
 * older build could arrive holding them, and this does not repair that, so older
 * tab entries may be left underneath.
 */
internal fun NavHostController.bottomMostTabRoute(): String? = tabRoutesOnStack().firstOrNull()

/** The tab destination highest on the back stack: the tab the viewer is in, with or without a page over it. */
internal fun NavHostController.topMostTabRoute(): String? = tabRoutesOnStack().lastOrNull()

private fun NavHostController.tabRoutesOnStack(): List<String> =
    entriesOnStack().mapNotNull { entry -> entry.destination.route?.takeIf { tabForRoute(it) != null } }

/** Every page that is open, from the bottom up. The only place here that reads this restricted API. */
internal fun NavHostController.entriesOnStack(): List<NavBackStackEntry> = currentBackStack.value

/** The route's tab, if it is one. */
internal fun tabForRoute(route: String): Tab? = Tab.entries.firstOrNull { it.route == route }

// Sizes and gaps measured from the iOS 27 tab bar.
private val BarHeight = 62.dp
internal val BarMargin = 21.dp
private val BarTopMargin = 8.dp
// Keep foldable/tablet chrome at the same physical footprint as the phone
// capsule instead of stretching one tab item across the expanded window.
internal val BarExpandedMaxWidth = 380.dp
private val ExpandedWindowBreakpoint = 600.dp
private val MinimizedSize = 48.dp
private val MinimizedMargin = 28.dp
internal val AccessoryHeight = 48.dp
private val AccessoryGap = 8.dp
private val InlineAccessoryGap = 14.dp
private val SelectionInset = 4.dp
// The held pill, as a lens: wider and taller than the bar it lies on.
private val LensGrowth = DpSize(22.dp, 19.dp)
private val PressedBarGrowth = DpSize(18.dp, 3.dp)
// Room around the bar for the lens to overhang.
private val LensOverhang = 16.dp
// Above this the system draws navigation buttons rather than a gesture handle.
private val GestureInsetMax = 32.dp

private val SelectedTint = Color(0xFFEDEDED)

// One spring drives the capsule resize, the accessory card's move and their
// fades, so they read as a single motion. A spring rather than a fixed-length
// tween: the bar flips with scroll direction, and a reversal mid-flight
// carries the current velocity into the new target instead of restarting a
// curve from rest. Timed to iOS, including its slight overshoot.
private fun <T> chromeMotion(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.82f, stiffness = 500f)

/**
 * Remote control or audiobook playback above the tab bar.
 *
 * The bar draws the one card, moving and resizing it between its resting
 * place above the capsule and the row beside the minimized control; [content]
 * draws only what goes inside, for the placement `inline` names.
 */
@Immutable
class BottomNavAccessory(
    /** Who holds the slot; a new holder takes over the same card (see [AccessoryOccupant]). */
    val key: Any,
    val content: @Composable (inline: Boolean) -> Unit,
)

/**
 * Floating glass tab bar, matching the iOS app's.
 *
 * One progress value, sprung between expanded (0) and minimized (1), drives
 * the bar's shape: the capsule shrinks into a circle holding the current tab's
 * icon while the other tabs blur away. The accessory card moves from above the
 * bar to beside that circle. [TabBarMotion] drives the selection pill, which
 * lifts into a lens while it is held or travels.
 */
@Composable
fun SiloBottomNavBar(
    currentTab: Tab,
    onTabSelected: (Tab) -> Unit,
    /** The tab content the glass shows; without it the bar is an opaque dark surface. */
    hazeState: HazeState? = null,
    /** iOS `tabBarMinimizeBehavior(.onScrollDown)`: the capsule collapses into
     *  one still-tappable control for the current tab. The caller decides when
     *  (MainScreen drives it from scrolling on every tab; see
     *  [BottomNavMinimizeTracker]); tapping the control should expand it. */
    minimizedToCurrentTab: Boolean = false,
    // Caller decides which tabs to render — used to hide the Downloads tab
    // when the user has no downloads in flight or on disk. Defaults to all
    // tabs for backwards-compat. None leaves out the capsule: the tabs are in
    // the sidebar, and only the accessory card floats here.
    tabs: List<Tab> = Tab.entries.toList(),
    /** What holds the accessory slot, if anything. It rests above the capsule,
     *  and moves into the row beside the minimized control (iOS inline tab
     *  bar accessory). Expanded windows keep it above, centred and no wider
     *  than the capsule. */
    accessory: BottomNavAccessory? = null,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
            .padding(bottom = barBottomMargin()),
    ) {
        val isExpandedWindow = maxWidth >= ExpandedWindowBreakpoint
        val minimizeProgress = animateFloatAsState(
            targetValue = if (minimizedToCurrentTab) 1f else 0f,
            animationSpec = chromeMotion(),
            label = "bottomNavMinimize",
        )
        // Expanded windows keep the card above the capsule.
        val inlineProgress = if (isExpandedWindow) ZeroState else minimizeProgress
        val inlineTarget = minimizedToCurrentTab && !isExpandedWindow

        // The last holder stays drawn while the card leaves.
        val lastAccessory = remember { arrayOfNulls<BottomNavAccessory>(1) }
        val presenceAnimation = animateFloatAsState(
            targetValue = if (accessory != null) 1f else 0f,
            animationSpec = chromeMotion(),
            label = "bottomNavAccessoryPresence",
        )
        if (accessory != null) lastAccessory[0] = accessory
        val presence = { presenceAnimation.value.coerceIn(0f, 1f) }
        val shownAccessory = accessory ?: lastAccessory[0]?.takeIf { presenceAnimation.value > 0.001f }

        val barWidth = (maxWidth - BarMargin * 2).coerceAtMost(BarExpandedMaxWidth)
        val inlineWidth = maxWidth - MinimizedMargin * 2 - MinimizedSize - InlineAccessoryGap

        Layout(
            content = {
                if (tabs.isEmpty()) {
                    Spacer(Modifier)
                } else {
                    TabCapsule(
                        currentTab = currentTab,
                        onTabSelected = onTabSelected,
                        hazeState = hazeState,
                        minimized = minimizedToCurrentTab,
                        progress = minimizeProgress,
                        tabs = tabs,
                        // Mobile shrinks toward the start edge; the expanded
                        // foldable/tablet bar stays centred in both states.
                        centered = isExpandedWindow,
                        expandedWidth = barWidth,
                    )
                }
                // After the tabs, so it stays above the lens's backdrop.
                if (shownAccessory != null) {
                    AccessoryCard(
                        accessory = shownAccessory,
                        hazeState = hazeState,
                        aboveWidth = barWidth,
                        inlineWidth = inlineWidth,
                        inlineProgress = inlineProgress,
                        inlineTarget = inlineTarget,
                        presence = presence,
                        // A leaving holder (its session ended) takes no touches.
                        inert = accessory == null,
                    )
                }
            },
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            val rowHeight = if (tabs.isEmpty()) 0 else BarHeight.roundToPx()
            val row = measurables[0].measure(Constraints.fixed(width, rowHeight))
            val card = measurables.getOrNull(1)?.measure(Constraints(maxWidth = width))
            val q = inlineProgress.value
            // Room above the capsule: the card's resting place, giving way as
            // the card moves inline and as it arrives or leaves.
            val cardRoom = if (card == null) 0f else (AccessoryHeight + AccessoryGap).toPx() * presence() * (1f - q)
            val rowTop = BarTopMargin.roundToPx() + cardRoom.roundToInt().coerceAtLeast(0)
            layout(width, rowTop + rowHeight) {
                row.place(0, rowTop)
                if (card != null) {
                    val restX = (width - barWidth.toPx()) / 2f
                    val inlineX = (MinimizedMargin + MinimizedSize + InlineAccessoryGap).toPx()
                    val restY = rowTop - (AccessoryHeight + AccessoryGap).toPx()
                    val inlineY = rowTop + (BarHeight - AccessoryHeight).toPx() / 2f
                    card.placeRelative(lerp(restX, inlineX, q).roundToInt(), lerp(restY, inlineY, q).roundToInt())
                }
            }
        }
    }
}

/**
 * iOS floats the bar 21pt above the screen's edge, over the home indicator.
 * Android's gesture handle fits under it the same way; navigation buttons
 * don't, so the bar stays clear of those.
 */
@Composable
internal fun barBottomMargin(): Dp {
    val inset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    return if (inset <= GestureInsetMax) BarMargin else inset + 8.dp
}

private val ZeroState: State<Float> = object : State<Float> {
    override val value: Float = 0f
}

/**
 * The one accessory card. Its width follows [inlineProgress] from the resting
 * card to the inline capsule; the two contents sit inside at their own widths
 * (so neither is squeezed), clipped by the card and crossfading. Only the
 * placement being moved to takes touches and TalkBack focus.
 */
@Composable
private fun AccessoryCard(
    accessory: BottomNavAccessory,
    hazeState: HazeState?,
    aboveWidth: Dp,
    inlineWidth: Dp,
    inlineProgress: State<Float>,
    inlineTarget: Boolean,
    presence: () -> Float,
    inert: Boolean,
) {
    // Contents are composed only while they can be seen or are being moved to.
    val showsAbove by remember(inlineTarget) { derivedStateOf { !inlineTarget || inlineProgress.value < 0.999f } }
    val showsInline by remember(inlineTarget) { derivedStateOf { inlineTarget || inlineProgress.value > 0.001f } }

    Box(
        modifier = Modifier
            .graphicsLayer { alpha = presence() }
            .layout { measurable, _ ->
                val width = lerp(aboveWidth.toPx(), inlineWidth.toPx(), inlineProgress.value).roundToInt().coerceAtLeast(0)
                val placeable = measurable.measure(Constraints.fixed(width, AccessoryHeight.roundToPx()))
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            .then(if (inert) InertModifier else Modifier),
    ) {
        SiloGlassCapsule(hazeState, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().clip(CircleShape)) {
            // A fixed composition order keeps each placement's state across
            // toggles; the one being moved to draws over the other and is
            // hit-tested first.
            listOf(false, true).forEach { inline ->
                if (if (inline) showsInline else showsAbove) {
                    val isTarget = inline == inlineTarget
                    Box(
                        modifier = Modifier
                            .zIndex(if (isTarget) 1f else 0f)
                            .wrapContentWidth(Alignment.Start, unbounded = true)
                            .width(if (inline) inlineWidth else aboveWidth)
                            .fillMaxHeight()
                            .graphicsLayer {
                                val q = inlineProgress.value
                                alpha = (if (inline) (q - 0.4f) / 0.6f else 1f - q / 0.6f).coerceIn(0f, 1f)
                            }
                            .then(if (isTarget) Modifier else InertModifier),
                    ) {
                        AccessoryOccupant(accessory, inline)
                    }
                }
            }
        }
    }
}

/** A placement fading out: no touches, nothing for TalkBack. */
private val InertModifier = Modifier
    .clearAndSetSemantics {}
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
    }

/**
 * Crossfade between the remote and audiobook bars as the card resizes.
 * Leaving content takes no touches or TalkBack focus: its session has ended.
 */
@Composable
private fun AccessoryOccupant(accessory: BottomNavAccessory, inline: Boolean) {
    AnimatedContent(
        targetState = accessory,
        contentKey = { it.key },
        transitionSpec = {
            (fadeIn(chromeMotion()) togetherWith fadeOut(chromeMotion()))
                .using(SizeTransform(clip = false) { _, _ -> chromeMotion() })
        },
        contentAlignment = Alignment.CenterStart,
        label = "bottomNavAccessoryHolder",
    ) { holder ->
        val leaving = transition.targetState != EnterExitState.Visible
        // The content colour the now-playing bars had on their own card.
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            Box(modifier = if (leaving) InertModifier else Modifier) {
                holder.content(inline)
            }
        }
    }
}

/**
 * The largest [value] seen while this composition lives, so content padding
 * derived from the chrome does not pull a list resting at its end downward
 * when the bar minimizes or playback ends. New [keys] (a new window size)
 * start over.
 *
 * [value] may read state that changes every frame (the chrome's live height
 * while the bar moves); readers of the result are invalidated only when it
 * grows, not on each of those frames.
 */
@Composable
internal fun rememberNonShrinking(vararg keys: Any?, value: () -> Dp): State<Dp> {
    val latest = rememberUpdatedState(value)
    return remember(*keys) {
        var held = 0f
        // Structural equality: readers hear only of a new (larger) value.
        derivedStateOf(structuralEqualityPolicy()) {
            // Monotonic, so recomputing it any number of times is harmless.
            held = maxOf(held, latest.value().value)
            Dp(held)
        }
    }
}

/**
 * Where everything in the bar sits, in pixels from the bar row's start edge.
 * Pure functions of the minimize progress and the pill's motion, read while
 * laying out and drawing so an animation frame recomposes nothing.
 */
private class TabBarGeometry(
    density: Density,
    private val rowWidth: Float,
    expandedWidth: Dp,
    private val tabCount: Int,
    private val centered: Boolean,
    private val rightToLeft: Boolean,
    private val progress: State<Float>,
    private val motion: TabBarMotion,
) : Density by density {
    private val expanded = expandedWidth.toPx()
    private val slots = expanded - SelectionInset.toPx() * 2
    // iOS's pills are a little wider than an even share, so neighbours overlap.
    private val pillWidth = max(slots / tabCount.coerceAtLeast(1) + 7.dp.toPx(), 86.dp.toPx()).coerceAtMost(slots)
    private val pitch = if (tabCount > 1) (slots - pillWidth) / (tabCount - 1) else 0f
    private val firstCenter = SelectionInset.toPx() + pillWidth / 2f

    val itemWidth: Int get() = pillWidth.roundToInt()

    /** How far the whole bar has swollen under a finger. */
    private val growth: Float get() = PressedBarGrowth.width.toPx() * motion.lift * (1f - progress.value).coerceIn(0f, 1f)

    /** The glass capsule within the row, from the start edge. */
    fun capsule(): Rect {
        val p = progress.value
        val width = lerp(expanded, MinimizedSize.toPx(), p) + growth
        val height = lerp(BarHeight.toPx(), MinimizedSize.toPx(), p) + PressedBarGrowth.height.toPx() * motion.lift
        val margin = lerp((rowWidth - expanded) / 2f, MinimizedMargin.toPx(), p)
        val left = if (centered) (rowWidth - width) / 2f else margin - growth / 2f
        return Rect(Offset(left, (BarHeight.toPx() - height) / 2f), Size(width, height))
    }

    /** The centre of the item at [position] (in tabs), from the capsule's start edge. */
    fun itemCenter(position: Float, isCurrent: Boolean = false): Float {
        val p = progress.value
        val swell = 1f + growth / expanded
        val width = capsule().width
        val resting = (firstCenter + pitch * position) * swell - if (centered) (expanded * swell - width) / 2f else 0f
        val minimized = if (centered) width / 2f else MinimizedSize.toPx() / 2f
        return if (isCurrent) lerp(resting, minimized, p) else resting
    }

    /** The resting pill, within the capsule, mirrored for drawing. */
    fun selection(): Rect = pill(capsule().size, DpSize.Zero)

    /** The lifted pill, within the row. */
    fun lens(): Rect = capsule().let { capsule ->
        val left = if (rightToLeft) rowWidth - capsule.right else capsule.left
        pill(capsule.size, LensGrowth).translate(left, capsule.top)
    }

    private fun pill(capsule: Size, extra: DpSize): Rect {
        val stretch = (abs(motion.velocity) * 0.008f).coerceAtMost(0.12f) * motion.lift
        val width = (pillWidth + extra.width.toPx() * motion.lift) * (1f + stretch)
        val height = (BarHeight - SelectionInset * 2 + extra.height * motion.lift).toPx() * (1f - stretch / 2f)
        val center = itemCenter(motion.position).let { if (rightToLeft) capsule.width - it else it }
        return Rect(Offset(center - width / 2f, (capsule.height - height) / 2f), Size(width, height))
    }

    /** The position under a touch at [x] in the capsule, within the bar's tabs. */
    fun positionAt(x: Float): Float {
        val fromStart = if (rightToLeft) capsule().width - x else x
        val position = if (pitch > 0f) (fromStart - firstCenter) / pitch else 0f
        return position.coerceIn(0f, (tabCount - 1).coerceAtLeast(0).toFloat())
    }
}

@Composable
private fun TabCapsule(
    currentTab: Tab,
    onTabSelected: (Tab) -> Unit,
    hazeState: HazeState?,
    minimized: Boolean,
    progress: State<Float>,
    tabs: List<Tab>,
    centered: Boolean,
    expandedWidth: Dp,
) {
    val motion = LocalTabBarMotion.current ?: rememberTabBarMotion()
    val currentIndex = tabs.indexOf(currentTab).coerceAtLeast(0)
    LaunchedEffect(motion, currentIndex, tabs.size) { motion.settleOn(currentIndex, tabs.size) }
    // A released pill waits for its tab to open. If that never happens (the
    // switch was refused), it goes back to the tab still showing.
    LaunchedEffect(motion, motion.isHeld) {
        if (!motion.isHeld) {
            delay(SelectionGraceMs)
            motion.settleOn(currentIndex, tabs.size)
        }
    }
    // The gesture below outlives recompositions; read these when it lands.
    val latestOnTabSelected by rememberUpdatedState(onTabSelected)
    val latestCurrentTab by rememberUpdatedState(currentTab)
    val density = LocalDensity.current
    val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Null when the bar can only be an opaque surface, which has no lens.
    val lensBackdrop = hazeState?.takeIf { supportsLiquidGlass }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rowWidth = constraints.maxWidth.toFloat()
        val geometry = remember(density, rowWidth, expandedWidth, tabs.size, centered, rightToLeft, progress, motion) {
            TabBarGeometry(density, rowWidth, expandedWidth, tabs.size, centered, rightToLeft, progress, motion)
        }
        val inCapsule = Modifier.layout { measurable, constraints ->
            val bounds = geometry.capsule()
            val placeable = measurable.measure(
                Constraints.fixed(bounds.width.roundToInt().coerceAtLeast(0), bounds.height.roundToInt().coerceAtLeast(0)),
            )
            layout(constraints.maxWidth, constraints.maxHeight) {
                placeable.placeRelative(bounds.left.roundToInt(), bounds.top.roundToInt())
            }
        }
        // The lens draws the bar and the page behind it as one layer.
        val overhang = with(density) { LensOverhang.toPx() }
        Box(
            Modifier
                .fillMaxSize()
                .outset(LensOverhang)
                .then(
                    if (supportsLiquidGlass && lensBackdrop != null) {
                        Modifier.tabBarLens(lens = { geometry.lens().translate(overhang, overhang) }, lift = { motion.lift })
                    } else {
                        Modifier
                    },
                ),
        ) {
            val isLifted by remember(motion) { derivedStateOf { motion.lift > 0.01f } }
            if (lensBackdrop != null && isLifted) {
                Box(Modifier.fillMaxSize().hazeBlur(HazeInput.Sources(lensBackdrop), SharpBackdropStyle))
            }
            Box(Modifier.fillMaxSize().padding(LensOverhang)) {
                val selection = remember(geometry, motion, lensBackdrop) {
                    GlassSelection(
                        bounds = geometry::selection,
                        amount = {
                            val resting = if (lensBackdrop != null) 1f - motion.lift else 1f
                            resting * (1f - progress.value * 2.5f).coerceIn(0f, 1f)
                        },
                    )
                }
                SiloGlassCapsule(hazeState, inCapsule, selection, glow = { motion.lift })
                TabItems(
                    currentTab = currentTab,
                    tabs = tabs,
                    minimized = minimized,
                    progress = progress,
                    geometry = geometry,
                    onTabSelected = onTabSelected,
                    modifier = inCapsule
                        .clip(CircleShape)
                        .pointerInput(minimized, tabs, geometry) {
                            // Minimized, the whole circle is one control.
                            if (minimized) {
                                detectTapGestures { latestOnTabSelected(latestCurrentTab) }
                                return@pointerInput
                            }
                            awaitEachGesture {
                                // Ahead of the items, which keep their click
                                // for TalkBack and keyboards only.
                                val down = awaitFirstDown(pass = PointerEventPass.Initial)
                                down.consume()
                                var position = geometry.positionAt(down.position.x)
                                // Stays null when the system cancels the touch.
                                var chosen: Tab? = null
                                var leftCurrentTab = false
                                motion.hold(position)
                                try {
                                    while (true) {
                                        val change = awaitPointerEvent(PointerEventPass.Initial)
                                            .changes.firstOrNull { it.id == down.id } ?: break
                                        if (change.isConsumed) break
                                        change.consume()
                                        if (tabs[position.roundToInt()] != latestCurrentTab) leftCurrentTab = true
                                        if (change.changedToUpIgnoreConsumed()) {
                                            chosen = tabs[position.roundToInt()]
                                            break
                                        }
                                        position = geometry.positionAt(change.position.x)
                                        motion.dragTo(position)
                                    }
                                } finally {
                                    motion.release(tabs.indexOf(chosen ?: latestCurrentTab).coerceAtLeast(0))
                                }
                                // Dragging back to the current tab backs out of a
                                // switch; it is not a tap on that tab.
                                chosen?.takeUnless { it == latestCurrentTab && leftCurrentTab }
                                    ?.let { latestOnTabSelected(it) }
                            }
                        },
                )
            }
        }
    }
}

private const val SelectionGraceMs = 700L

private val SharpBackdropStyle = HazeBlurStyle {
    blurRadius(0.dp)
    noiseFactor(0f)
}

/** The tabs' icons and labels. The current one follows the capsule into its circle; the others blur away. */
@Composable
private fun TabItems(
    currentTab: Tab,
    tabs: List<Tab>,
    minimized: Boolean,
    progress: State<Float>,
    geometry: TabBarGeometry,
    onTabSelected: (Tab) -> Unit,
    modifier: Modifier,
) {
    Layout(
        modifier = modifier,
        content = {
            tabs.forEach { tab ->
                val isCurrent = tab == currentTab
                TabItem(
                    tab = tab,
                    selected = isCurrent,
                    progress = progress,
                    interactive = isCurrent || !minimized,
                    expandsTabBar = isCurrent && minimized,
                    onClick = { onTabSelected(tab) },
                )
            }
        },
    ) { measurables, constraints ->
        val height = BarHeight.roundToPx()
        val placeables = measurables.map { it.measure(Constraints.fixed(geometry.itemWidth, height)) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeables.forEachIndexed { index, placeable ->
                val center = geometry.itemCenter(index.toFloat(), isCurrent = tabs[index] == currentTab)
                placeable.placeRelative(
                    (center - placeable.width / 2f).roundToInt(),
                    (constraints.maxHeight - height) / 2,
                )
            }
        }
    }
}

@Composable
private fun TabItem(
    tab: Tab,
    selected: Boolean,
    progress: State<Float>,
    /** False for the other tabs while minimized: they are fading out under
     *  the current tab's control and must not take touches or TalkBack focus. */
    interactive: Boolean,
    /** The lone control of the minimized bar: activating it expands the bar. */
    expandsTabBar: Boolean,
    onClick: () -> Unit,
) {
    val tint = if (selected) SelectedTint else Color.White
    val label = stringResource(tab.labelRes)
    // selectable (not clickable) so TalkBack announces which tab is active —
    // the pill alone is not perceivable. Minimized, the control also exposes
    // the standard Expand action, so TalkBack reports it as collapsed and
    // offers expanding the bar in its own localized wording; a double-tap
    // expands it too.
    Box(
        modifier = Modifier
            .then(if (interactive) Modifier else Modifier.clearAndSetSemantics {})
            .selectable(
                selected = selected,
                enabled = interactive,
                interactionSource = null,
                indication = null,
                role = Role.Tab,
                onClick = onClick,
            )
            .then(
                if (expandsTabBar) {
                    Modifier.semantics {
                        expand {
                            onClick()
                            true
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        Icon(
            imageVector = tab.icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier
                .align(Alignment.Center)
                .size(tab.iconSize)
                .graphicsLayer {
                    val p = progress.value
                    // Centred in the circle once minimized, above the label before.
                    translationY = lerp(-6.8.dp.toPx(), 0f, if (selected) p else 0f)
                    if (!selected) fadeAway(p)
                },
        )
        BasicText(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                color = tint,
                lineHeight = 1.2.em,
                letterSpacing = 0.4.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
            autoSize = TextAutoSize.StepBased(minFontSize = 7.sp, maxFontSize = 10.sp, stepSize = 0.5.sp),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 4.dp)
                .graphicsLayer {
                    translationY = 14.2.dp.toPx()
                    fadeAway(progress.value)
                },
        )
    }
}

/** iOS blurs what leaves the minimizing bar as it fades. */
private fun GraphicsLayerScope.fadeAway(progress: Float) {
    alpha = (1f - progress * 1.8f).coerceIn(0f, 1f)
    val radius = 6.dp.toPx() * progress
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alpha > 0f && radius > 0.5f) {
        renderEffect = BlurEffect(radius, radius, TileMode.Decal)
    }
}

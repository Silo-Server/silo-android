package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.domain.player.MarkerTimeline
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.VersionChapter
import org.siloserver.silo.playback.trickplay.TrickplayTarget
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.theme.LeftToRight
import java.util.Date
import kotlin.math.roundToLong

/** Where focus should land in the controls. */
internal sealed interface TvIdleOverlayFocusTarget {
    data object Scrubber : TvIdleOverlayFocusTarget

    /** A button, such as the one a closing menu returns to. */
    data class Button(val target: TvTransportTarget) : TvIdleOverlayFocusTarget

    /** A row, at the card it was left from. */
    data class Row(val row: TvShelfRow) : TvIdleOverlayFocusTarget

    /** The row [down] rows under the first, whichever it is, and [aside] cards from where it opens. */
    data class RowBelow(val down: Int = 0, val aside: Int = 0) : TvIdleOverlayFocusTarget

    companion object {
        /** The controls always open here. */
        val Pause = Button(TvTransportTarget.PlayPause)
    }
}

internal data class TvIdleOverlayFocusRequest(
    val target: TvIdleOverlayFocusTarget = TvIdleOverlayFocusTarget.Pause,
    val nonce: Int = 0,
    /** The press that asked, spent once focus has moved. */
    val pressedAt: Long = -1L,
)

/** What the timeline shows. It alone follows the playback clock. */
internal class TvTimelineSource(
    val clock: StateFlow<PlaybackClock>,
    /** An unanswered room seek, shown as the position while it is set. */
    val pendingSeekSec: Double?,
    /** The end of what is loaded, for a viewer at the given position. */
    val bufferedEndSec: (position: Double) -> Double,
    val chapters: List<VersionChapter>,
    val markers: MarkerTimeline,
)

/** The rows under the buttons. */
internal class TvShelfContent(
    val chapters: List<VersionChapter>,
    /** The file [chapterStill] takes its pictures from. Null when it has none. */
    val chapterSource: TrickplayTarget?,
    val chapterStill: suspend (Double) -> ImageBitmap?,
    val onSelectChapter: (Int) -> Unit,
    /** The next episodes in order, or else what is on deck. */
    val upcoming: List<NextEpisodeState>,
    val playingSeason: Int?,
    val onPlayUpcoming: (NextEpisodeState) -> Unit,
    val onDeck: List<TvOnDeckItem>,
    val onPlayOnDeck: (TvOnDeckItem) -> Unit,
    val overview: String?,
    /** Read where the Info card is drawn: playback stats change all the time, and mostly nobody looks. */
    val facts: @Composable () -> List<Pair<String, String>>,
    val onOpenInfo: () -> Unit,
) {
    val rows: List<TvShelfRow> = buildList {
        if (chapters.isNotEmpty()) add(TvShelfRow.Chapters)
        if (upcoming.isNotEmpty() || onDeck.isNotEmpty()) add(TvShelfRow.UpNext)
        add(TvShelfRow.Info)
    }
}

/**
 * The player's controls, mirroring tvOS `TVPlayerChrome`: what plays and the
 * time of day at the top, and the timeline, the buttons and the rows at the
 * bottom. While a row has focus the whole lower block moves up as one layer.
 */
@Composable
internal fun TvPlayerIdleOverlay(
    /**
     * False while the controls are hidden. They stay built, out of sight,
     * focus and TalkBack's way, and follow nothing, so opening them costs a
     * fraction of building them.
     */
    visible: Boolean,
    title: String,
    /** "S1 E4 · The Old Church · 48m" under the title. */
    subtitle: String?,
    timeline: TvTimelineSource,
    shelf: TvShelfContent,
    shelfState: TvShelfState,
    playbackSpeed: Double,
    menus: List<TvPlayerMenu>,
    /** The menu open over the controls, or null. While set, the controls are out of focus. */
    openMenu: TvPlayerMenu?,
    onOpenMenu: (TvPlayerMenu) -> Unit,
    onMenuPlaced: (TvPlayerMenu, Int) -> Unit,
    onTimelineFocusChanged: (Boolean) -> Unit,
    onButtonFocused: (TvTransportTarget) -> Unit,
    /** The button Down from the timeline, Up from the rows and Back return to. */
    lastButton: () -> TvTransportTarget,
    isPaused: Boolean,
    isScrubbing: Boolean,
    scrubPreviewSec: Double,
    scrubThumbnail: ImageBitmap?,
    onPlayPause: () -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    /** Whether a place can be picked: a guest of a Watch Party may not. */
    onBeginScrub: () -> Boolean,
    onUpdateScrub: (Double) -> Unit,
    onCommitScrub: () -> Unit,
    onCancelScrub: () -> Unit,
    focusRequest: TvIdleOverlayFocusRequest,
    /** The request with this nonce is done: focus is where it was sent. */
    onFocusLanded: (nonce: Int) -> Unit,
    onNextEpisode: (() -> Unit)?,
    /** The next button leads to another pick of a shuffle of films. */
    picksAnother: Boolean,
    titleReturnLabel: String?,
    onReturnToTitle: () -> Unit,
    /** "Return to 18:50" after a long jump, while it is offered. */
    returnLabel: String?,
    /** How much of its time is over, from 0 to 1. */
    returnProgress: () -> Float,
    onReturn: () -> Unit,
    onHide: () -> Unit,
    /** The Watch Party or remote capsule holds the corner; the clock stands under it. */
    cornerTaken: Boolean,
    skipBackSeconds: Int,
    skipForwardSeconds: Int,
    /** False in a Watch Party, where one member's picking must not pause the others. */
    pausesToPick: Boolean,
    pausedWith: () -> Long?,
) {
    val timelineFocus = remember { FocusRequester() }
    val buttonFocus = remember { TvTransportFocus() }
    val menuOpen = openMenu != null
    val latestMenuOpen by rememberUpdatedState(menuOpen)
    var timelineHasFocus by remember { mutableStateOf(false) }
    var focusedButton by remember { mutableStateOf<TvTransportTarget?>(null) }
    val latestOnTimelineFocusChanged by rememberUpdatedState(onTimelineFocusChanged)
    fun left() {
        latestOnTimelineFocusChanged(false)
        shelfState.reset()
    }
    LaunchedEffect(visible) {
        if (visible) return@LaunchedEffect
        latestOnTimelineFocusChanged(false)
        // The rows stay where they are while the controls fade.
        delay(TvPlayerMetrics.HIDE_MS.toLong())
        shelfState.reset()
    }
    DisposableEffect(Unit) { onDispose(::left) }

    fun entryOf(row: TvShelfRow): Int = when (row) {
        TvShelfRow.Chapters -> chapterIndexAt(shelf.chapters, timeline.clock.value.position)
        else -> 0
    }

    val latestRows by rememberUpdatedState(shelf.rows)
    val latestEntryOf by rememberUpdatedState { row: TvShelfRow -> entryOf(row) }
    val latestOnFocusLanded by rememberUpdatedState(onFocusLanded)
    LaunchedEffect(focusRequest.nonce) {
        // A menu owns focus while it is open; the request that comes with its
        // closing names where focus goes next.
        if (latestMenuOpen) {
            latestOnFocusLanded(focusRequest.nonce)
            return@LaunchedEffect
        }
        val target = focusRequest.target
        val row = when (target) {
            is TvIdleOverlayFocusTarget.Row -> target.row
            is TvIdleOverlayFocusTarget.RowBelow -> latestRows[target.down.coerceAtMost(latestRows.lastIndex)]
            else -> null
        }
        if (row != null) {
            shelfState.enter(row, latestEntryOf(row))
            if (target is TvIdleOverlayFocusTarget.RowBelow && target.aside != 0) shelfState.nudge(target.aside)
            latestOnFocusLanded(focusRequest.nonce)
            return@LaunchedEffect
        }
        buttonFocus.arrivedBy = focusRequest.pressedAt
        val requester = when (target) {
            is TvIdleOverlayFocusTarget.Button -> buttonFocus.requester(target.target)
            else -> timelineFocus
        }
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = requester::requestFocus,
            isFocused = {
                if (target is TvIdleOverlayFocusTarget.Button) focusedButton == target.target else timelineHasFocus
            },
        )
        latestOnFocusLanded(focusRequest.nonce)
    }

    fun focusLastButton(pressedAt: Long) {
        buttonFocus.arrivedBy = pressedAt
        buttonFocus.requester(lastButton()).claimFocusOrReport(target = "player_transport", action = "back_to_buttons")
    }

    val isShelfOpen = shelfState.focused != null || openMenu == TvPlayerMenu.Info
    // Read only where it is drawn, so the rows open without a new layout.
    val rise = animateFloatAsState(
        targetValue = if (isShelfOpen) 1f else 0f,
        animationSpec = tween(TvPlayerMetrics.OPEN_MS, easing = TvPlayerMetrics.EaseOut),
        label = "shelfRise",
    )

    TvPlayerControlsFrame(
        visible = visible,
        shelfOpen = isShelfOpen,
        menuOpen = menuOpen,
        // Info stands in for the controls.
        replaced = openMenu == TvPlayerMenu.Info,
        modifier = Modifier
            .shelfEntryKeys(shelfState, enabled = visible && !menuOpen && !isScrubbing) { from, down, pressedAt ->
                val to = shelf.rows.indexOf(from) + if (down) 1 else -1
                if (to < 0) focusLastButton(pressedAt) else shelf.rows.getOrNull(to)?.let { shelfState.enter(it, entryOf(it)) }
            }
            .onPreviewKeyEvent { event ->
                // The activity's key bridge takes these first; the same rules
                // for a press that reaches here.
                when (
                    tvPlayerIdleOverlayRemoteKeyAction(
                        keyCode = event.nativeKeyEvent.keyCode,
                        action = event.nativeKeyEvent.action,
                        repeatCount = event.nativeKeyEvent.repeatCount,
                        metaState = event.nativeKeyEvent.metaState,
                    )
                ) {
                    TvPlayerRemoteKeyAction.PlayPause -> onPlayPause()
                    TvPlayerRemoteKeyAction.SkipBack -> onSkipBack()
                    TvPlayerRemoteKeyAction.SkipForward -> onSkipForward()
                    TvPlayerRemoteKeyAction.OpenPlaybackMenu -> onOpenMenu(TvPlayerMenu.Playback)
                    TvPlayerRemoteKeyAction.Stop, TvPlayerRemoteKeyAction.ConsumeOnly -> Unit
                    TvPlayerRemoteKeyAction.FocusTransport, null -> return@onPreviewKeyEvent false
                }
                true
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = TvPlayerChrome.SideInset)
                .padding(top = TvPlayerMetrics.Top),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    // A menu can reach up to here.
                    .graphicsLayer { alpha = if (menuOpen) 0f else 1f }
                    .semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    style = TvPlayerType.HeaderTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = TvPlayerHeaderWidth),
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = TvPlayerType.HeaderLine.copy(color = Color.White.copy(alpha = 0.82f)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = TvPlayerHeaderWidth),
                    )
                }
            }
            TvPlayerClock(
                timeline = timeline,
                active = visible,
                playbackSpeed = playbackSpeed,
                modifier = Modifier.padding(top = if (cornerTaken) 68.dp else 0.dp),
            )
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .graphicsLayer { translationY = (1f - rise.value) * TvPlayerMetrics.ShelfRise.toPx() },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                LeftToRight {
                    TvPlayerTimeline(
                        source = timeline,
                        active = visible,
                        isScrubbing = isScrubbing,
                        scrubPreviewSec = scrubPreviewSec,
                        scrubThumbnail = scrubThumbnail,
                        focus = timelineFocus,
                        focusEnabled = visible && !menuOpen,
                        isPaused = isPaused,
                        pausesToPick = pausesToPick,
                        pausedWith = pausedWith,
                        onPlayPause = onPlayPause,
                        onSkipBack = onSkipBack,
                        onSkipForward = onSkipForward,
                        skipBackSeconds = skipBackSeconds,
                        skipForwardSeconds = skipForwardSeconds,
                        onBeginScrub = onBeginScrub,
                        onUpdateScrub = onUpdateScrub,
                        onCommitScrub = onCommitScrub,
                        onCancelScrub = onCancelScrub,
                        onMoveDown = ::focusLastButton,
                        onExitWhenIdle = onHide,
                        modifier = Modifier
                            .padding(horizontal = TvPlayerChrome.SideInset)
                            .onFocusChanged {
                                if (it.hasFocus) shelfState.onLeft()
                                if (timelineHasFocus != it.hasFocus) {
                                    timelineHasFocus = it.hasFocus
                                    onTimelineFocusChanged(it.hasFocus)
                                }
                            },
                    )
                }
                Spacer(Modifier.height(TvPlayerMetrics.ButtonSpacing))
                Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.padding(horizontal = TvPlayerChrome.SideInset)) {
                    // Pause comes first from the left in every language.
                    LeftToRight { TvPlayerTransportCluster(
                        isPlaying = !isPaused,
                        onPlayPause = onPlayPause,
                        titleReturnLabel = titleReturnLabel,
                        onReturnToTitle = onReturnToTitle,
                        menus = menus,
                        openMenu = openMenu,
                        onOpenMenu = onOpenMenu,
                        onNextEpisode = onNextEpisode,
                        picksAnother = picksAnother,
                        enabled = visible && !menuOpen && !isScrubbing,
                        focus = buttonFocus,
                        onMoveUp = { timelineFocus.claimFocusOrReport(target = "player_scrubber", action = "buttons_move_up") },
                        onMoveDown = { shelf.rows.firstOrNull()?.let { shelfState.enter(it, entryOf(it)) } },
                        onFocusedTarget = { target ->
                            focusedButton = target
                            onButtonFocused(target)
                        },
                        onMenuPlaced = onMenuPlaced,
                        modifier = Modifier
                            // Told at once: a button names itself a frame later, when a row may have been entered since.
                            .onFocusChanged { if (it.hasFocus) shelfState.onLeft() else focusedButton = null }
                            .graphicsLayer { alpha = if (isScrubbing) 0f else 1f },
                    ) }
                    if (isScrubbing) {
                        Text(text = stringResource(CommonR.string.player_scrubber_hint), style = TvPlayerType.ControlLabel, maxLines = 1)
                    }
                }
                Spacer(Modifier.height(TvPlayerMetrics.ShelfSpacing))
                TvPlayerShelfRows(
                    shelf = shelf,
                    state = shelfState,
                    clock = timeline.clock,
                    active = visible,
                    enabled = visible && !menuOpen && !isScrubbing,
                    entry = { entryOf(it) },
                    onLeave = ::focusLastButton,
                    modifier = Modifier.graphicsLayer { alpha = if (menuOpen || isScrubbing) 0f else 1f },
                )
            }
            // A menu reaches over the end of the button row.
            if (visible && returnLabel != null && !isScrubbing && !menuOpen) {
                TvReturnButton(
                    label = returnLabel,
                    progress = returnProgress,
                    focus = buttonFocus,
                    enabled = !menuOpen,
                    onClick = {
                        // This button leaves with what it offers.
                        buttonFocus.requester(TvTransportTarget.PlayPause)
                            .claimFocusOrReport(target = "player_transport", action = "return_to")
                        onReturn()
                    },
                    onMoveUp = { timelineFocus.claimFocusOrReport(target = "player_scrubber", action = "corner_move_up") },
                    onMoveDown = { shelf.rows.firstOrNull()?.let { shelfState.enter(it, entryOf(it)) } },
                    onFocusedTarget = { focusedButton = it },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .onFocusChanged { if (it.hasFocus) shelfState.onLeft() }
                        .padding(end = TvPlayerChrome.SideInset, bottom = TvPlayerMetrics.ShelfOpen + TvPlayerMetrics.ShelfSpacing),
                )
                // Offered for a few seconds only: focus must not leave with it.
                DisposableEffect(Unit) {
                    onDispose {
                        if (focusedButton == TvTransportTarget.Corner) {
                            buttonFocus.requester(TvTransportTarget.PlayPause)
                                .claimFocusOrReport(target = "player_transport", action = "return_to_gone")
                        }
                    }
                }
            }
        }
    }
}

/**
 * The controls' layer: the shades behind them, and nothing at all while they
 * are hidden. What stands in it stays built, so opening costs a fraction.
 */
@Composable
internal fun TvPlayerControlsFrame(
    visible: Boolean,
    /** A row is open, or on its way. The shade is there at once: growing it would draw it anew each frame. */
    shelfOpen: Boolean,
    menuOpen: Boolean,
    /** Something full size stands in for the controls. */
    replaced: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    // They come at once and fade away.
    val shown = animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = if (visible) snap() else tween(TvPlayerMetrics.HIDE_MS),
        label = "controlsFade",
    )
    val stands by remember { derivedStateOf { shown.value > 0f } }
    Box(
        modifier = modifier
            .fillMaxSize()
            // Hidden, they are measured but stand nowhere, so nothing that
            // changes in them draws a frame.
            .layout { measurable, constraints ->
                val controls = measurable.measure(constraints)
                layout(controls.width, controls.height) { if (visible || stands) controls.place(0, 0) }
            }
            .graphicsLayer { alpha = if (replaced) 0f else if (visible) 1f else shown.value }
            .then(if (menuOpen || !visible) Modifier.clearAndSetSemantics {} else Modifier)
            .drawBehind {
                // Only as tall as they darken: less to blend over the video.
                val from = size.height * if (shelfOpen) 0.24f else 0.45f
                val to = size.height * if (shelfOpen) 0.62f else 0.88f
                drawRect(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = if (shelfOpen) 0.86f else 0.78f)), startY = from, endY = to,
                    ),
                    topLeft = Offset(0f, from),
                )
                val top = size.height * 0.26f
                drawRect(
                    Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.66f), Color.Transparent), endY = top),
                    size = Size(size.width, top),
                )
            },
        content = content,
    )
}

/** "Return to 18:50", at the end of the button row or over the bare picture, where OK takes it. */
@Composable
internal fun TvReturnButton(
    label: String,
    focus: TvTransportFocus,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onMoveUp: () -> Unit = {},
    onMoveDown: () -> Unit = {},
    onFocusedTarget: (TvTransportTarget) -> Unit = {},
    isLit: Boolean = false,
    icon: ImageVector = Icons.AutoMirrored.Rounded.Undo,
    /** Runs while the button is offered, as on the skip pills. Read only where it is drawn. */
    progress: (() -> Float)? = null,
) {
    TvPlayerButton(
        label = label,
        progress = progress,
        icon = icon,
        target = TvTransportTarget.Corner,
        focus = focus,
        enabled = enabled,
        onClick = onClick,
        onMoveUp = onMoveUp,
        onMoveDown = onMoveDown,
        onFocusedTarget = onFocusedTarget,
        modifier = modifier,
        isProminent = true,
        isLit = isLit,
    )
}

/** Dark enough behind the line itself for a bright picture, and the room around it. */
internal fun Modifier.tvPeekShade(): Modifier = background(
    Brush.verticalGradient(0f to Color.Transparent, 0.42f to Color.Black.copy(alpha = 0.6f), 1f to Color.Black.copy(alpha = 0.75f)),
).padding(top = 60.dp, bottom = TvPlayerMetrics.PeekBottom)

/** The timeline by itself, after a skip over the picture. */
@Composable
internal fun BoxScope.TvPlayerTimelinePeek(source: TvTimelineSource) {
    val focus = remember { FocusRequester() }
    Box(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .tvPeekShade()
            .padding(horizontal = TvPlayerChrome.SideInset)
            .clearAndSetSemantics {},
    ) {
        LeftToRight {
            TvPlayerTimeline(source = source, active = true, isScrubbing = false, focus = focus, focusEnabled = false, isPaused = false, overPicture = true)
        }
    }
}

@Composable
private fun TvPlayerTimeline(
    source: TvTimelineSource,
    /** Whether it follows the clock. */
    active: Boolean,
    isScrubbing: Boolean,
    focus: FocusRequester,
    focusEnabled: Boolean,
    isPaused: Boolean,
    modifier: Modifier = Modifier,
    /** By itself, without the controls' shade. */
    overPicture: Boolean = false,
    scrubPreviewSec: Double = 0.0,
    scrubThumbnail: ImageBitmap? = null,
    pausesToPick: Boolean = false,
    pausedWith: () -> Long? = { null },
    onPlayPause: () -> Unit = {},
    onSkipBack: () -> Unit = {},
    onSkipForward: () -> Unit = {},
    skipBackSeconds: Int = 10,
    skipForwardSeconds: Int = 30,
    onBeginScrub: () -> Boolean = { false },
    onUpdateScrub: (Double) -> Unit = {},
    onCommitScrub: () -> Unit = {},
    onCancelScrub: () -> Unit = {},
    onMoveDown: (pressedAt: Long) -> Unit = {},
    onExitWhenIdle: () -> Unit = {},
) {
    // The player ticks several times a second and the times shown change once,
    // so the bar is drawn once: a pixel is longer than a second anyway.
    val clock by followed(source.clock, active) { it.position.toLong() to it.duration }
    val position = source.pendingSeekSec ?: clock.position
    val shown = if (isScrubbing) scrubPreviewSec else position
    val ticks = remember(source.chapters) {
        source.chapters.map { ChapterInfo(timeSec = it.startSeconds, title = it.title.ifBlank { null }) }
    }
    TvPlayerScrubber(
        modifier = modifier,
        focusEnabled = focusEnabled,
        positionSec = position,
        durationSec = clock.duration,
        bufferedAheadSec = (source.bufferedEndSec(position) - position).coerceAtLeast(0.0),
        overPicture = overPicture,
        isScrubbing = isScrubbing,
        scrubPreviewSec = scrubPreviewSec,
        previewThumbnail = scrubThumbnail,
        chapters = ticks,
        markers = source.markers,
        // A menu or Up Next took the timeline away; nobody confirmed the place.
        cancelOnBlur = true,
        skipBackSeconds = skipBackSeconds,
        skipForwardSeconds = skipForwardSeconds,
        onSkipBack = onSkipBack,
        onSkipForward = onSkipForward,
        onBeginScrub = onBeginScrub,
        onUpdateScrub = onUpdateScrub,
        onCommitScrub = onCommitScrub,
        onCancelScrub = onCancelScrub,
        onRequestFocus = focus,
        onPlayPause = onPlayPause,
        isPaused = isPaused,
        pausesToPick = pausesToPick,
        pausedWith = pausedWith,
        chapterTitle = source.chapters.getOrNull(chapterIndexAt(source.chapters, shown))?.let { tvChapterTitle(it) },
        onMoveDownToTransport = onMoveDown,
        onExitWhenIdle = onExitWhenIdle,
    )
}

/** [flow]'s value while [active], and only when what [shown] takes from it changes. */
@Composable
private fun <T, K> followed(flow: StateFlow<T>, active: Boolean, shown: (T) -> K): State<T> {
    // Read again as it turns active, so the first frame is not an old one.
    val state = remember(flow, active) { mutableStateOf(flow.value) }
    val latestShown by rememberUpdatedState(shown)
    LaunchedEffect(flow, active) {
        if (active) flow.collect { if (latestShown(it) != latestShown(state.value)) state.value = it }
    }
    return state
}

internal fun chapterIndexAt(chapters: List<VersionChapter>, positionSec: Double): Int =
    chapters.indexOfLast { it.startSeconds <= positionSec }.coerceAtLeast(0)

@Composable
internal fun tvChapterTitle(chapter: VersionChapter): String = chapter.title.ifBlank {
    stringResource(CommonR.string.options_chapterNumbered, LocaleFormat.integer(chapter.index + 1, currentNumberLocale()))
}

/**
 * The time of day, and when what plays ends. Both change by the minute, so
 * they are drawn by the minute.
 */
@Composable
private fun TvPlayerClock(timeline: TvTimelineSource, active: Boolean, playbackSpeed: Double, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val locale = currentFormatLocale()
    val format = remember(context, configuration, locale) {
        val localized = context.createConfigurationContext(
            android.content.res.Configuration(configuration).apply { setLocale(locale) },
        )
        android.text.format.DateFormat.getTimeFormat(localized)
    }
    val minutes by produceState(minutesOf(timeline, playbackSpeed), timeline.clock, playbackSpeed, active) {
        while (active) {
            value = minutesOf(timeline, playbackSpeed)
            delay(CLOCK_CHECK_MS)
        }
    }
    TvClockTexts(
        time = format.format(Date(minutes.first * MINUTE_MS)),
        ends = minutes.second?.let { format.format(Date(it * MINUTE_MS)) },
        modifier = modifier,
    )
}

@Composable
internal fun TvClockTexts(time: String, ends: String?, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = time,
            style = TvPlayerType.Clock,
            maxLines = 1,
        )
        if (ends != null) {
            Text(
                text = stringResource(CommonR.string.player_scrubber_endsAt, ends),
                style = TvPlayerType.TimeRow.copy(fontWeight = FontWeight.Medium, color = Color.White.copy(alpha = 0.8f)),
                maxLines = 1,
            )
        }
    }
}

private fun minutesOf(timeline: TvTimelineSource, speed: Double): Pair<Long, Long?> {
    val now = System.currentTimeMillis()
    val clock = timeline.clock.value
    val end = clock.duration.takeIf { it > 0 && speed > 0 }?.let { duration ->
        now + ((duration - clock.position).coerceAtLeast(0.0) / speed * 1_000).roundToLong()
    }
    return now / MINUTE_MS to end?.let { it / MINUTE_MS }
}

private const val MINUTE_MS = 60_000L
private const val CLOCK_CHECK_MS = 2_000L

@Composable
private fun TvPlayerShelfRows(
    shelf: TvShelfContent,
    state: TvShelfState,
    clock: StateFlow<PlaybackClock>,
    active: Boolean,
    enabled: Boolean,
    entry: (TvShelfRow) -> Int,
    onLeave: (pressedAt: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val playing by followed(clock, active) { chapterIndexAt(shelf.chapters, it.position) }
    val currentChapter = chapterIndexAt(shelf.chapters, playing.position)
    // Without a single picture, a row of empty frames says less than the names.
    val offersPictures by produceState(shelf.chapters.any { it.thumbnailUrl != null }, shelf.chapters, shelf.chapterSource) {
        value = shelf.chapters.any { it.thumbnailUrl != null } ||
            shelf.chapterSource != null && shelf.chapters.firstOrNull()?.let { shelf.chapterStill(it.startSeconds) } != null
    }
    // The server makes pictures while a title plays. The cards don't change size under the viewer's focus.
    var hasPictures by remember { mutableStateOf(offersPictures) }
    val inUse = state.focused != null
    LaunchedEffect(offersPictures, inUse) { if (!inUse) hasPictures = offersPictures }
    val upNextTitle = stringResource(if (shelf.upcoming.isEmpty()) CommonR.string.upNext_onDeck else CommonR.string.tv_player_nextEpisodes)
    val cards = remember(shelf) {
        shelf.rows.associateWith { row ->
            when (row) {
                // Their pictures come later, and names can repeat.
                TvShelfRow.Chapters -> shelf.chapters.indices.toList()
                TvShelfRow.UpNext -> shelf.upcoming.map { it.contentId }.ifEmpty { shelf.onDeck.map { it.contentId } }
                else -> listOf(row.name)
            }
        }
    }
    TvPlayerShelf(
        cards = cards,
        state = state,
        enabled = enabled,
        title = { row ->
            when (row) {
                TvShelfRow.Chapters -> stringResource(CommonR.string.options_tabChapters)
                TvShelfRow.UpNext -> upNextTitle
                else -> stringResource(CommonR.string.options_tabInfo)
            }
        },
        cardWidth = { row -> (if (row == TvShelfRow.Chapters && !hasPictures) TextCardSize else PictureCardSize).width },
        entry = entry,
        onLeave = onLeave,
        modifier = modifier,
    ) { row, index, focus ->
        when (row) {
            TvShelfRow.Chapters -> shelf.chapters.getOrNull(index)?.let { chapter ->
                val isCurrent = index == currentChapter
                val name = tvChapterTitle(chapter)
                val time = formatScrubberTime(chapter.startSeconds)
                val playing = tvNowPlayingLabel().takeIf { isCurrent }
                if (hasPictures) {
                    TvPlayerPictureCard(name, playing, time, isCurrent, { shelf.onSelectChapter(index) }, focus) {
                        ChapterPicture(chapter, shelf.chapterSource, shelf.chapterStill)
                    }
                } else {
                    TvPlayerTextCard(name, time, playing, { shelf.onSelectChapter(index) }, focus)
                }
            }
            TvShelfRow.UpNext -> if (shelf.upcoming.isNotEmpty()) {
                shelf.upcoming.getOrNull(index)?.let { UpcomingCard(it, shelf.playingSeason, { shelf.onPlayUpcoming(it) }, focus) }
            } else {
                shelf.onDeck.getOrNull(index)?.let { OnDeckCard(it, { shelf.onPlayOnDeck(it) }, focus) }
            }
            else -> TvPlayerInfoCard(
                overview = shelf.overview,
                facts = shelf.facts(),
                onClick = shelf.onOpenInfo,
                focus = focus,
                modifier = Modifier.fillParentCardWidth(),
            )
        }
    }
}

/** As wide as the screen between its margins. */
@Composable
internal fun Modifier.fillParentCardWidth(): Modifier =
    widthIn(min = LocalConfiguration.current.screenWidthDp.dp - TvPlayerChrome.SideInset * 2)
        .widthIn(max = LocalConfiguration.current.screenWidthDp.dp - TvPlayerChrome.SideInset * 2)

/** The server's own still, else one from the scrub previews of [source], once there is one. */
@Composable
private fun BoxScope.ChapterPicture(chapter: VersionChapter, source: TrickplayTarget?, still: suspend (Double) -> ImageBitmap?) {
    if (chapter.thumbnailUrl != null) {
        ThumbhashImage(
            url = chapter.thumbnailUrl,
            thumbhash = chapter.thumbnailThumbhash,
            contentDescription = null,
            crossfadeMillis = 0,
            modifier = Modifier.matchParentSize(),
        )
        return
    }
    // Another file has its own pictures, also where its chapters start at the same times.
    var picture by remember(source, chapter.startSeconds) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(source, chapter.startSeconds) { if (source != null) picture = still(chapter.startSeconds) }
    Box(Modifier.matchParentSize().background(MissingPicture)) {
        picture?.let {
            Image(bitmap = it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
    }
}

private val MissingPicture = Brush.verticalGradient(listOf(Color(0xFF333333), Color(0xFF1A1A1A)))

@Composable
private fun UpcomingCard(episode: NextEpisodeState, playingSeason: Int?, onClick: () -> Unit, focus: Modifier) {
    val spoilers = org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs.current
    val hidden = episode.isEpisode && spoilers.hidesImage(episode.isUnwatched, episode.stillIsEpisodeStill)
    TvPlayerEpisodeCard(
        mark = if (!episode.isEpisode) null else {
            tvEpisodeMark(
                episode.seasonNumber, episode.episodeNumber, playingSeason, episode.episodeLabels, episode.airDate, episode.episodeNumberEnd,
            )
        },
        title = episode.title.orEmpty().ifBlank {
            // The date an episode is named by stands in for its made-up number.
            if (!episode.isEpisode || EpisodeLabel.airDate(episode.episodeLabels, episode.airDate) != null) ""
            else stringResource(CommonR.string.detail_episode, LocaleFormat.integer(episode.episodeNumber, currentNumberLocale()))
        },
        runtime = episode.runtimeMinutes.takeIf { it > 0 }?.let { hoursMinutesLabel(it, showZeroMinutes = true) },
        onClick = onClick,
        focus = focus,
    ) {
        ThumbhashImage(
            // A spoiler stays a blur.
            url = episode.stillUrl.takeUnless { hidden }, thumbhash = episode.stillThumbhash, contentDescription = null, crossfadeMillis = 0,
            modifier = Modifier.matchParentSize(),
        )
    }
}

@Composable
private fun OnDeckCard(item: TvOnDeckItem, onClick: () -> Unit, focus: Modifier) {
    val spoilers = org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs.current
    val hidden = spoilers.hidesImage(item.unwatchedEpisode, item.artIsEpisodeStill)
    TvPlayerEpisodeCard(
        // Of another series, so "E3" alone would say too little.
        mark = tvEpisodeMark(item.seasonNumber, item.episodeNumber, null, item.episodeLabels, item.airDate),
        title = item.title,
        runtime = item.runtimeMinutes.takeIf { it > 0 }?.let { hoursMinutesLabel(it, showZeroMinutes = true) },
        onClick = onClick,
        focus = focus,
    ) {
        ThumbhashImage(
            // A spoiler stays a blur.
            url = item.artUrl.takeUnless { hidden }, thumbhash = item.artThumbhash, contentDescription = null, crossfadeMillis = 0,
            modifier = Modifier.matchParentSize(),
        )
    }
}

/** "Paused" in the corner while the picture stands still without its controls. */
@Composable
internal fun BoxScope.TvPausedLabel() {
    TvPlayerCapsule(
        icon = Icons.Rounded.Pause,
        text = stringResource(CommonR.string.player_seek_paused),
        modifier = Modifier.align(Alignment.TopEnd).padding(top = TvPlayerMetrics.Top, end = TvPlayerChrome.SideInset),
    )
}

/** A word over the picture, or under the clock. */
@Composable
internal fun TvPlayerCapsule(icon: ImageVector, text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .background(TvPlayerChrome.CapsuleFill, androidx.compose.foundation.shape.RoundedCornerShape(percent = 50))
            .padding(horizontal = 11.dp, vertical = 5.5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
        Text(text = text, style = TvPlayerType.ControlLabel.copy(color = Color.White, fontFeatureSettings = "tnum"), maxLines = 1)
    }
}

/** What plays never runs into the clock. */
internal val TvPlayerHeaderWidth = 540.dp

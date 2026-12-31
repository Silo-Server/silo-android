package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.tv.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved

/**
 * Where everything stands in the TV player, measured from the edges of the
 * screen: Apple TV's `TVPlayerMetrics` at half scale.
 */
internal object TvPlayerMetrics {
    val Top = 30.dp
    val ButtonHeight = 33.dp

    /** Between the times under the timeline and the buttons. */
    val ButtonSpacing = 9.dp

    /** What shows of the rows under the buttons, and their room while one has focus. */
    val ShelfPeek = 59.dp
    val ShelfOpen = 188.dp
    val RowHeight = 175.dp
    val ShelfSpacing = 10.dp

    /** How far the controls rise when a row takes focus. */
    val ShelfRise = ShelfOpen - ShelfPeek

    /** The bottom of the button row while no row has focus. */
    val ButtonsBottom = ShelfPeek + ShelfSpacing

    /** What subtitles rise above. */
    val DockHeight = 155.dp

    /** The bottom of a menu, which stands over the timeline, and how tall one gets. */
    val MenuBottom = 163.dp
    val MenuMaxHeight = 290.dp

    /** The timeline alone stands lower, out of the picture's way. */
    val PeekBottom = 50.dp
    val PeekHeight = 100.dp

    /** Rows open and close at this pace, everything together. */
    const val OPEN_MS = 240
    val EaseOut = CubicBezierEasing(0f, 0f, 0.58f, 1f)

    /** The controls come at once and fade away. The timeline by itself fades both ways. */
    const val HIDE_MS = 200
    const val PEEK_FADE_MS = 120
}

/** The rows under the buttons, in the order they stand. */
internal enum class TvShelfRow { Chapters, UpNext, RecentChannels, Neighbours, Info }

/**
 * Which row and card has focus, and where each row was left. Focus moves
 * between rows by request: a row further down is not built until it is near.
 */
@Stable
internal class TvShelfState {
    /** The row that has focus. */
    var focused by mutableStateOf<TvShelfRow?>(null)
        internal set
    internal var request by mutableStateOf<Request?>(null)
        private set
    private val left = mutableStateMapOf<TvShelfRow, Int>()

    /** Counts the closings, after which each row stands at its start again. */
    internal var closings by mutableIntStateOf(0)
        private set

    internal data class Request(val row: TvShelfRow, val index: Int, val nonce: Int)

    /**
     * The row in view: the one with focus, or the one focus is on its way to.
     * A menu that opened from a row takes focus from it, and that row must
     * still be there to come back to.
     */
    internal val current: TvShelfRow? get() = focused ?: request?.row

    /** Focus is back on the buttons or the timeline: the rows start from the first again. */
    internal fun onLeft() {
        request = null
    }

    /** Focuses the card at [index] of [row]. */
    fun returnTo(row: TvShelfRow, index: Int) {
        left[row] = index
        enter(row, index)
    }

    /** Focuses [row] at the card it was left from, the first time at [entry]. */
    fun enter(row: TvShelfRow, entry: Int) {
        request = Request(row, left[row] ?: entry, (request?.nonce ?: 0) + 1)
    }

    /** A row was asked for and has no focus yet. */
    internal val isEntering: Boolean get() = request != null && focused == null

    /** Left or Right came that early: it counts from the card focus is on its way to. */
    internal fun nudge(by: Int) {
        request = request?.let { asked ->
            val last = (counts[asked.row] ?: Int.MAX_VALUE) - 1
            asked.copy(index = (asked.index.coerceAtMost(last) + by).coerceIn(0, last.coerceAtLeast(0)), nonce = asked.nonce + 1)
        }
    }

    /** How many cards each row has, for presses that come before the row does. */
    internal val counts = mutableMapOf<TvShelfRow, Int>()

    internal fun onCardFocused(row: TvShelfRow, index: Int) {
        focused = row
        left[row] = index
    }

    /** The controls closed: the next opening starts afresh. */
    fun reset() {
        focused = null
        request = null
        left.clear()
        closings++
    }
}

/**
 * Quick presses after Down belong to the row that is being entered, not to the
 * buttons above it. [onVertical] goes on from that row.
 */
@Composable
internal fun Modifier.shelfEntryKeys(
    state: TvShelfState,
    enabled: Boolean,
    onVertical: (from: TvShelfRow, down: Boolean, pressedAt: Long) -> Unit,
): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return onPreviewKeyEvent { event ->
        val row = state.request?.row
        if (!enabled || row == null || event.type != KeyEventType.KeyDown || !state.isEntering) return@onPreviewKeyEvent false
        when (event.key) {
            Key.DirectionLeft, Key.DirectionRight -> state.nudge(if ((event.key == Key.DirectionRight) != rtl) 1 else -1)
            Key.DirectionUp, Key.DirectionDown ->
                if (event.nativeKeyEvent.repeatCount == 0) onVertical(row, event.key == Key.DirectionDown, event.nativeKeyEvent.downTime)
            else -> return@onPreviewKeyEvent false
        }
        true
    }
}

/**
 * Rows one above the other, one at a time in view. It always has the height of
 * an open row; the caller moves the whole block, so nothing is laid out again
 * while it opens. Only the row in view and its neighbours are built.
 */
@Composable
internal fun TvPlayerShelf(
    rows: List<TvShelfRow>,
    state: TvShelfState,
    enabled: Boolean,
    title: @Composable (TvShelfRow) -> String,
    count: (TvShelfRow) -> Int,
    entry: (TvShelfRow) -> Int,
    /** Up from the first row, back to the buttons. */
    onLeave: (pressedAt: Long) -> Unit,
    modifier: Modifier = Modifier,
    /** One card; [focus] belongs on its focusable. */
    card: @Composable (row: TvShelfRow, index: Int, focus: Modifier) -> Unit,
) {
    SideEffect { rows.forEach { state.counts[it] = count(it) } }
    val shownIndex = rows.indexOf(state.current).coerceAtLeast(0)
    val scrolled by animateFloatAsState(
        targetValue = shownIndex.toFloat(),
        animationSpec = tween(TvPlayerMetrics.OPEN_MS, easing = TvPlayerMetrics.EaseOut),
        label = "shelfRow",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(TvPlayerMetrics.ShelfOpen)
            .clipToBounds()
            .onFocusChanged { if (!it.hasFocus) state.focused = null },
    ) {
        rows.forEachIndexed { index, row ->
            // The next row is there to go to; the others cost nothing until then.
            if (index !in shownIndex - 1..shownIndex + 1) return@forEachIndexed
            key(row) {
                Column(
                    modifier = Modifier
                        .offset(y = TvPlayerMetrics.RowHeight * index)
                        .graphicsLayer { translationY = -scrolled * TvPlayerMetrics.RowHeight.toPx() }
                        .fillMaxWidth()
                        .height(TvPlayerMetrics.RowHeight),
                ) {
                    Text(
                        text = title(row),
                        style = TvPlayerType.ShelfTitle.copy(color = Color.White.copy(alpha = 0.95f)),
                        maxLines = 1,
                        modifier = Modifier
                            .padding(horizontal = TvPlayerChrome.SideInset)
                            .semantics { heading() },
                    )
                    Spacer(Modifier.height(4.dp))
                    ShelfCards(
                        row = row,
                        state = state,
                        enabled = enabled,
                        count = count(row),
                        entry = entry(row),
                        onMove = { down, pressedAt ->
                            val next = index + if (down) 1 else -1
                            when {
                                next < 0 -> onLeave(pressedAt)
                                next < rows.size -> state.enter(rows[next], entry(rows[next]))
                            }
                        },
                        card = card,
                    )
                }
            }
        }
    }
}

@Composable
private fun ShelfCards(
    row: TvShelfRow,
    state: TvShelfState,
    enabled: Boolean,
    count: Int,
    entry: Int,
    onMove: (down: Boolean, pressedAt: Long) -> Unit,
    card: @Composable (row: TvShelfRow, index: Int, focus: Modifier) -> Unit,
) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (entry - 1).coerceAtLeast(0))
    // The rows stay built while the controls are hidden, and their place with them.
    val start by rememberUpdatedState((entry - 1).coerceAtLeast(0))
    LaunchedEffect(state.closings) { if (state.closings > 0) list.scrollToItem(start) }
    val target = remember { FocusRequester() }
    val request = state.request?.takeIf { it.row == row }
    var focusedCard by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(request, count) {
        if (request == null || count == 0) return@LaunchedEffect
        val index = request.index.coerceIn(0, count - 1)
        if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem((index - 1).coerceAtLeast(0))
        requestFocusUntilObserved(
            maxAttempts = SHELF_FOCUS_ATTEMPTS,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = { focusedCard != null },
        )
    }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    CompositionLocalProvider(LocalBringIntoViewSpec provides org.siloserver.silo.tv.ui.theme.TvSmoothBringIntoViewSpec) {
        LazyRow(
            state = list,
            contentPadding = PaddingValues(horizontal = TvPlayerChrome.SideInset, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .focusGroup()
                .onPreviewKeyEvent { event ->
                    val down = event.type == KeyEventType.KeyDown
                    when (event.key) {
                        Key.DirectionUp, Key.DirectionDown -> {
                            if (down) onMove(event.key == Key.DirectionDown, event.nativeKeyEvent.downTime)
                            true
                        }
                        // A row ends where it ends: focus must not wander to the buttons above.
                        Key.DirectionLeft, Key.DirectionRight -> {
                            val onward = (event.key == Key.DirectionRight) != rtl
                            focusedCard == if (onward) count - 1 else 0
                        }
                        else -> false
                    }
                },
        ) {
            items(count, key = { it }) { index ->
                val isTarget = index == (request?.index?.coerceIn(0, count - 1) ?: entry)
                Box(
                    Modifier.onFocusChanged {
                        if (it.hasFocus) {
                            focusedCard = index
                            state.onCardFocused(row, index)
                        } else if (focusedCard == index) {
                            focusedCard = null
                        }
                    },
                ) {
                    // Out of focus under a menu, but still laid out. Focus only comes when a row is entered:
                    // when a button goes, it would look for a card by itself and scroll the row.
                    val gate = Modifier.focusProperties { canFocus = enabled && state.request != null }
                    card(row, index, if (isTarget) gate.focusRequester(target) else gate)
                }
            }
        }
    }
}

private const val SHELF_FOCUS_ATTEMPTS = 30
private val PictureInset = 4.dp

/** A 16:9 picture with a title and a line under it. Focus rings the picture; the text stays on the shade. */
@Composable
internal fun TvPlayerPictureCard(
    title: String,
    caption: String?,
    badge: String?,
    isCurrent: Boolean,
    onClick: () -> Unit,
    focus: Modifier,
    /** Says which card this is, over its picture. */
    tag: String? = null,
    picture: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val isFocused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier = focus
            .width(PictureWidth)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = listOfNotNull(title, badge, tag, caption).joinToString(", ")
                selected = isCurrent
            },
    ) {
        Box(
            modifier = Modifier
                .size(PictureWidth, PictureHeight)
                .clearAndSetSemantics {}
                .then(
                    when {
                        isFocused -> Modifier.border(3.dp, TvPlayerChrome.Paper, RoundedCornerShape(11.dp))
                        isCurrent -> Modifier.border(1.5.dp, Color.White.copy(alpha = 0.65f), RoundedCornerShape(11.dp))
                        else -> Modifier
                    },
                )
                .padding(PictureInset)
                .clip(shape)
                .background(Color(0xFF212121)),
        ) {
            picture()
            if (tag != null) PictureLabel(tag, Modifier.align(Alignment.TopStart))
            if (badge != null) PictureLabel(badge, Modifier.align(Alignment.BottomEnd))
        }
        TvRollingText(
            text = title,
            style = TvPlayerType.ButtonLabel,
            // The room of the line under it, where there is none.
            lines = if (caption == null) 2 else 1,
            rolling = isFocused,
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 5.dp).clearAndSetSemantics {},
        )
        if (caption != null) {
            Text(
                text = caption,
                style = TvPlayerType.RowDetail,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp).clearAndSetSemantics {},
            )
        }
    }
}

@Composable
private fun PictureLabel(text: String, modifier: Modifier) {
    Text(
        text = text,
        style = TvPlayerType.Figures.copy(fontWeight = FontWeight.SemiBold, color = TvPlayerChrome.Paper),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .padding(4.dp)
            .background(Color.Black.copy(alpha = 0.76f), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

/**
 * An episode or a title that plays instead of this one. The picture stands on
 * a solid strip with a play symbol, so that nobody takes it for a chapter.
 */
@Composable
internal fun TvPlayerEpisodeCard(
    /** "E3". Null for a film. */
    mark: String?,
    title: String,
    runtime: String?,
    onClick: () -> Unit,
    focus: Modifier,
    picture: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val isFocused by interaction.collectIsFocusedAsState()
    val ink = if (isFocused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = focus
            .size(PictureWidth, EpisodeCardHeight)
            .clip(shape)
            .background(if (isFocused) TvPlayerChrome.Paper else EpisodeStrip)
            .border(if (isFocused) 3.dp else 0.5.dp, if (isFocused) TvPlayerChrome.Paper else TvPlayerChrome.GlassStroke, shape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = listOfNotNull(mark, title, runtime).joinToString(", ") },
    ) {
        Box(
            Modifier.fillMaxWidth().height(EpisodePictureHeight).clearAndSetSemantics {}.background(Color(0xFF212121)),
            content = picture,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.padding(start = 8.dp, end = 10.dp, top = 6.dp).clearAndSetSemantics {},
        ) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = ink, modifier = Modifier.size(16.dp))
            Text(
                text = mark.orEmpty(),
                style = TvPlayerType.Figures.copy(color = ink, fontWeight = FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (runtime != null) Text(text = runtime, style = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.74f)), maxLines = 1)
        }
        TvRollingText(
            text = title,
            style = TvPlayerType.ButtonLabel.copy(color = ink),
            lines = 2,
            rolling = isFocused,
            modifier = Modifier.padding(horizontal = 10.dp).clearAndSetSemantics {},
        )
    }
}

private val EpisodeStrip = Color(0xFF2B2D33)
private val EpisodePictureHeight = 76.dp
private val EpisodeCardHeight = 144.dp

private val PictureWidth = 168.dp
private val PictureHeight = 96.dp

/** What a chapter's picture takes inside its card. */
internal val ChapterPictureWidth = PictureWidth - PictureInset * 2
internal val ChapterPictureHeight = PictureHeight - PictureInset * 2

/** A time and a title, for a title whose server has no chapter pictures. */
@Composable
internal fun TvPlayerTextCard(
    title: String,
    time: String,
    caption: String?,
    onClick: () -> Unit,
    focus: Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val isFocused by interaction.collectIsFocusedAsState()
    val ink = if (isFocused) TvPlayerChrome.Ink else TvPlayerChrome.Paper
    Column(
        modifier = focus
            .size(width = 176.dp, height = 113.dp)
            .background(
                when {
                    isFocused -> TvPlayerChrome.Paper
                    caption != null -> Color.White.copy(alpha = 0.2f)
                    else -> CardRest
                },
                RoundedCornerShape(10.dp),
            )
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = listOfNotNull(title, time, caption).joinToString(", ")
                selected = caption != null
            }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(Modifier.clearAndSetSemantics {}) {
            Text(text = time, style = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.74f)), modifier = Modifier.weight(1f))
            if (caption != null) Text(text = caption, style = TvPlayerType.RowDetail.copy(color = ink.copy(alpha = 0.74f)), maxLines = 1)
        }
        TvRollingText(
            text = title,
            style = TvPlayerType.ButtonLabel.copy(color = ink),
            lines = 4,
            rolling = isFocused,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

private val CardRest = Color(0xFF292929).copy(alpha = 0.9f)

/** What plays in a few lines. Select opens all of it. */
@Composable
internal fun TvPlayerInfoCard(
    overview: String?,
    facts: List<Pair<String, String>>,
    onClick: () -> Unit,
    focus: Modifier,
    modifier: Modifier = Modifier,
    /** When a channel's program is on. */
    time: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val isFocused by interaction.collectIsFocusedAsState()
    val hint = stringResource(CommonR.string.player_info_selectForDetails)
    Row(
        modifier = focus
            .then(modifier)
            .background(if (isFocused) Color.White.copy(alpha = 0.13f) else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClickLabel = hint, onClick = onClick)
            .semantics(mergeDescendants = true) { role = Role.Button }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(35.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (!overview.isNullOrBlank()) {
                Text(
                    text = overview,
                    style = TvPlayerType.Body.copy(color = TvPlayerChrome.Paper.copy(alpha = 0.86f), lineHeight = TvPlayerType.Row.lineHeight),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (time != null) Text(text = time, style = TvPlayerType.RowDetail, maxLines = 1)
                Text(text = hint, style = TvPlayerType.RowDetail, modifier = Modifier.graphicsLayer { alpha = if (isFocused) 1f else 0f })
            }
        }
        Column(modifier = Modifier.width(380.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            facts.forEach { (label, value) ->
                Row(horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                    Text(text = label, style = TvPlayerType.RowDetail, maxLines = 1)
                    Text(
                        text = value,
                        style = TvPlayerType.ButtonValue.copy(textAlign = androidx.compose.ui.text.style.TextAlign.End),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** "Now playing" for the chapter under the playhead, as TalkBack says it. */
@Composable
internal fun tvNowPlayingLabel(): String = stringResource(CommonR.string.player_chapters_nowPlaying)

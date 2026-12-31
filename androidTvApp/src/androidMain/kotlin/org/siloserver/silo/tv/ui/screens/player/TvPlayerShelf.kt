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
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.theme.TvSmoothBringIntoViewSpec
import org.siloserver.silo.tv.ui.theme.endTextAlign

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
 * Which row and card has focus, and where each row was left. A card is known by
 * what it stands for, so focus stays with it when others come or go. Focus moves
 * between rows by request: a row further down is not built until it is near.
 */
@Stable
internal class TvShelfState {
    /** The row that has focus. */
    var focused by mutableStateOf<TvShelfRow?>(null)
        internal set
    internal var request by mutableStateOf<Request?>(null)
        private set
    private var requests = 0

    /** The request that is over, whether or not focus has come. */
    private var answered by mutableIntStateOf(0)

    /** What the cards of each row stand for. */
    private var cards: Map<TvShelfRow, List<Any>> = emptyMap()
    private val left = mutableMapOf<TvShelfRow, Place>()
    private val requesters = mutableMapOf<Pair<TvShelfRow, Any?>, FocusRequester>()

    /** The focus of the card that stands for [key]. */
    internal fun requester(row: TvShelfRow, key: Any?): FocusRequester = requesters.getOrPut(row to key) { FocusRequester() }

    /** Counts the closings, after which each row stands at its start again. */
    internal var closings by mutableIntStateOf(0)
        private set

    /** A card, and where it stood: if it goes, the one in its place stands in for it. */
    internal data class Place(val key: Any?, val index: Int) {
        fun among(cards: List<Any>): Int =
            cards.indexOf(key).takeIf { it >= 0 } ?: index.coerceIn(0, cards.lastIndex.coerceAtLeast(0))
    }

    internal data class Request(val row: TvShelfRow, val place: Place, val nonce: Int)

    /** A row was asked for, and focus is not there yet. */
    internal val isEntering: Boolean get() = request.let { it != null && it.nonce != answered }

    /**
     * The row in view: the one focus is on its way to, or the one that has it.
     * A menu that opened from a row takes focus from it, and that row must
     * still be there to come back to.
     */
    internal val current: TvShelfRow? get() = if (isEntering) request?.row else focused ?: request?.row

    /** How many cards each row has, for presses that come before the row does. */
    internal val counts: Map<TvShelfRow, Int> get() = cards.mapValues { it.value.size }

    private fun ask(row: TvShelfRow, index: Int) {
        request = Request(row, Place(cards[row]?.getOrNull(index), index), ++requests)
    }

    /** Focuses the card at [index] of [row], or the one that stands for [key] where that has moved. */
    fun returnTo(row: TvShelfRow, index: Int, key: Any? = null) {
        left[row] = Place(key ?: cards[row]?.getOrNull(index), index)
        enter(row, index)
    }

    /** Focuses [row] at the card it was left from, the first time at [entry]. */
    fun enter(row: TvShelfRow, entry: Int) {
        val place = left[row]
        ask(row, if (place == null) entry else cards[row]?.let(place::among) ?: place.index)
    }

    /** Left or Right came that early: it counts from the card focus is on its way to. */
    internal fun nudge(by: Int) {
        val asked = request ?: return
        val cards = cards[asked.row]
        val last = cards?.lastIndex?.coerceAtLeast(0) ?: Int.MAX_VALUE
        ask(asked.row, ((cards?.let(asked.place::among) ?: asked.place.index) + by).coerceIn(0, last))
    }

    /** Whether focus has been in [row] since the controls opened. */
    internal fun wasIn(row: TvShelfRow): Boolean = row in left

    /** The cards as they are now. Where the one with focus has gone, or its whole row, the nearest one takes it. */
    internal fun show(now: Map<TvShelfRow, List<Any>>, enabled: Boolean, entry: (TvShelfRow) -> Int) {
        if (now == cards) return
        cards = now
        for (place in left) {
            val index = now[place.key]?.indexOf(place.value.key) ?: -1
            if (index >= 0) place.setValue(place.value.copy(index = index))
        }
        val row = request?.row ?: return
        if (!enabled) return
        val place = left[row]
        if (row !in now) {
            (now.keys.firstOrNull { it > row } ?: now.keys.lastOrNull())?.let { enter(it, entry(it)) }
        } else if (!isEntering && place != null && place.key !in now.getValue(row)) {
            enter(row, place.index)
            // At once, while the old card is still laid out. Without anything in focus Android goes to the first button.
            val next = now.getValue(row).let { cards -> cards.getOrNull(place.among(cards)) }
            requester(row, next).claimFocusOrReport(target = "player_shelf", action = "card_is_gone")
        }
    }

    internal fun onCardFocused(row: TvShelfRow, key: Any) {
        focused = row
        left[row] = Place(key, cards[row]?.indexOf(key) ?: 0)
    }

    /** [asked] is over. */
    internal fun onAnswered(asked: Request) {
        answered = asked.nonce
    }

    /** Focus is back on the buttons or the timeline: the rows start from the first again. */
    internal fun onLeft() {
        request = null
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
 * button or the card it was entered from. [onVertical] goes on from that row.
 */
@Composable
internal fun Modifier.shelfEntryKeys(
    state: TvShelfState,
    enabled: Boolean,
    onVertical: (from: TvShelfRow, down: Boolean, pressedAt: Long) -> Unit,
): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // A press of OK that came too early, by when it went down.
    val spent = remember { longArrayOf(-1L) }
    return onPreviewKeyEvent { event ->
        val isSelect = event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter
        // The rest of it is spent as well: the card that has focus by now would take the release.
        if (isSelect && event.nativeKeyEvent.downTime == spent[0]) return@onPreviewKeyEvent true
        val row = state.request?.row
        if (!enabled || row == null || event.type != KeyEventType.KeyDown || !state.isEntering) return@onPreviewKeyEvent false
        when {
            // Nobody has seen yet which card it would take.
            isSelect -> spent[0] = event.nativeKeyEvent.downTime
            event.key == Key.DirectionLeft || event.key == Key.DirectionRight ->
                state.nudge(if ((event.key == Key.DirectionRight) != (rtl && !row.runsLeftToRight)) 1 else -1)
            event.key == Key.DirectionUp || event.key == Key.DirectionDown -> if (event.nativeKeyEvent.repeatCount == 0) {
                val asked = state.request
                onVertical(row, event.key == Key.DirectionDown, event.nativeKeyEvent.downTime)
                // Back to a button that never lost focus, which therefore says nothing.
                if (event.key == Key.DirectionUp && state.request == asked) state.onLeft()
            }
            else -> return@onPreviewKeyEvent false
        }
        true
    }
}

/** Time runs left to right in every language, as on the timeline. */
private val TvShelfRow.runsLeftToRight: Boolean get() = this == TvShelfRow.Chapters

/**
 * Rows one above the other, one at a time in view. It always has the height of
 * an open row; the caller moves the whole block, so nothing is laid out again
 * while it opens. Only the row in view and its neighbours are built.
 */
@Composable
internal fun TvPlayerShelf(
    /** The rows, and what each of their cards stands for, such as a channel's id. */
    cards: Map<TvShelfRow, List<Any>>,
    state: TvShelfState,
    enabled: Boolean,
    title: @Composable (TvShelfRow) -> String,
    cardWidth: (TvShelfRow) -> Dp,
    entry: (TvShelfRow) -> Int,
    /** Up from the first row, back to the buttons. */
    onLeave: (pressedAt: Long) -> Unit,
    modifier: Modifier = Modifier,
    /** One card; [focus] belongs on its focusable. */
    card: @Composable (row: TvShelfRow, index: Int, focus: Modifier) -> Unit,
) {
    // Compose stops at a key that comes twice, should a server ever send one.
    val keys = remember(cards) { cards.mapValues { (_, keys) -> if (keys.toSet().size == keys.size) keys else keys.indices.toList() } }
    val rows = remember(keys) { keys.keys.toList() }
    SideEffect { state.show(keys, enabled, entry) }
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
            // The next row is there to go to; the others cost nothing until then. The one with
            // focus stays until the row it goes to has it.
            if (index !in shownIndex - 1..shownIndex + 1 && row != state.focused) return@forEachIndexed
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
                    val direction = if (row.runsLeftToRight) LayoutDirection.Ltr else LocalLayoutDirection.current
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        ShelfCards(
                            row = row,
                            state = state,
                            enabled = enabled,
                            keys = keys.getValue(row),
                            cardWidth = cardWidth(row),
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
}

@Composable
private fun ShelfCards(
    row: TvShelfRow,
    state: TvShelfState,
    enabled: Boolean,
    keys: List<Any>,
    cardWidth: Dp,
    entry: Int,
    onMove: (down: Boolean, pressedAt: Long) -> Unit,
    card: @Composable (row: TvShelfRow, index: Int, focus: Modifier) -> Unit,
) {
    val list = rememberLazyListState()
    val request = state.request?.takeIf { it.row == row }
    val target = request?.place?.among(keys) ?: entry
    // Puts a card in the middle, as far as the ends of the row allow.
    val centered = with(LocalDensity.current) {
        (TvPlayerChrome.SideInset - (LocalConfiguration.current.screenWidthDp.dp - cardWidth) / 2).roundToPx()
    }
    // The rows stay built while the controls are hidden. Until focus has been in one it stands at the card
    // it opens at, which moves on with the title. Before it is laid out, or it would jump there on screen.
    DisposableEffect(target, keys, centered, state.closings) {
        if (!state.wasIn(row)) list.requestScrollToItem(target, centered)
        onDispose { }
    }
    var focusedCard by remember { mutableStateOf<Any?>(null) }
    val awaited by rememberUpdatedState(keys.getOrNull(target))
    LaunchedEffect(request, keys.isEmpty()) {
        if (request == null || keys.isEmpty() || !state.isEntering) return@LaunchedEffect
        if (list.layoutInfo.visibleItemsInfo.none { it.index == target }) list.scrollToItem(target, centered)
        requestFocusUntilObserved(
            maxAttempts = SHELF_FOCUS_ATTEMPTS,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = { state.requester(row, awaited).requestFocus() },
            isFocused = { focusedCard != null && focusedCard == awaited },
        )
        state.onAnswered(request)
    }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    CompositionLocalProvider(LocalBringIntoViewSpec provides TvSmoothBringIntoViewSpec) {
        LazyRow(
            state = list,
            contentPadding = PaddingValues(horizontal = TvPlayerChrome.SideInset, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                            focusedCard == if (onward) keys.lastOrNull() else keys.firstOrNull()
                        }
                        else -> false
                    }
                },
        ) {
            itemsIndexed(keys, key = { _, key -> key }) { index, key ->
                Box(
                    Modifier.onFocusChanged {
                        if (it.hasFocus) {
                            focusedCard = key
                            state.onCardFocused(row, key)
                        } else if (focusedCard == key) {
                            focusedCard = null
                        }
                    },
                ) {
                    // Out of focus under a menu, but still laid out. Focus only comes when a row is entered:
                    // when a button goes, it would look for a card by itself and scroll the row.
                    val gate = Modifier.focusProperties { canFocus = enabled && state.request != null }
                    card(row, index, gate.focusRequester(state.requester(row, key)))
                }
            }
        }
    }
}

private const val SHELF_FOCUS_ATTEMPTS = 30

/** A card gives way a little while OK is down on it. */
internal fun Modifier.givesWay(pressed: State<Boolean>): Modifier = graphicsLayer {
    val scale = if (pressed.value) 0.98f else 1f
    scaleX = scale
    scaleY = scale
}

/** The surface of a card that turns white with focus, as every control of the player does. */
internal fun Modifier.playerCard(isFocused: Boolean, isCurrent: Boolean, focusBorder: Dp = 0.dp): Modifier = this
    .clip(CardShape)
    .background(if (isFocused) Color.White else if (isCurrent) Color.White.copy(alpha = 0.2f) else CardRest)
    .border(
        if (isFocused) focusBorder else 0.5.dp,
        Color.White.copy(alpha = if (isFocused) 1f else if (isCurrent) 0.4f else 0.14f),
        CardShape,
    )

private val CardShape = RoundedCornerShape(10.dp)
private val CardRest = Color(0xFF262626)

/** What stands beside a card's title. */
private const val DETAIL_ALPHA = 0.74f

/** Behind a picture that is still loading. */
private val PictureRest = Color(0xFF212121)
private val PictureShape = RoundedCornerShape(7.dp)

/** A chapter's or an episode's card. */
internal val PictureCardSize = DpSize(150.dp, 137.dp)
internal val ChapterPictureSize = DpSize(150.dp, 84.5.dp)
internal val TextCardSize = DpSize(165.dp, 96.dp)

/** A 16:9 picture with a title and a line under it. Focus rings the picture; the text stays on the shade. */
@Composable
internal fun TvPlayerPictureCard(
    title: String,
    caption: String?,
    badge: String?,
    isCurrent: Boolean,
    onClick: () -> Unit,
    focus: Modifier,
    size: DpSize = ChapterPictureSize,
    titleLines: Int = 2,
    /** A play mark beside the title. */
    plays: Boolean = false,
    /** Why it can't be chosen, over the picture. */
    note: String? = null,
    picture: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val isFocused by interaction.collectIsFocusedAsState()
    Column(
        modifier = focus
            .width(size.width)
            .givesWay(interaction.collectIsPressedAsState())
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = listOfNotNull(title, badge, note, caption).joinToString(", ")
                selected = isCurrent
            },
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clearAndSetSemantics {}
                .drawWithContent {
                    drawContent()
                    // Around the picture with a gap, or right on its edge.
                    if (isFocused) drawRing(outset = 4.5.dp, width = 3.dp, corner = 11.5.dp, alpha = 1f)
                    else if (isCurrent) drawRing(outset = 0.dp, width = 1.5.dp, corner = 7.dp, alpha = 0.65f)
                }
                .clip(PictureShape)
                .background(PictureRest),
        ) {
            picture()
            if (note != null) PictureLabel(note, Modifier.align(Alignment.TopStart), Icons.Rounded.Schedule)
            if (badge != null) PictureLabel(badge, Modifier.align(Alignment.BottomEnd))
        }
        Row(Modifier.padding(top = 6.dp).clearAndSetSemantics {}, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (plays) Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
            TvRollingText(text = title, style = TvPlayerType.CardTitle.copy(color = Color.White), lines = titleLines, rolling = isFocused)
        }
        if (caption != null) {
            Text(
                text = caption,
                style = TvPlayerType.CardDetail.copy(color = Color.White.copy(alpha = 0.7f), fontWeight = FontWeight.Normal),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.5.dp).clearAndSetSemantics {},
            )
        }
    }
}

private fun DrawScope.drawRing(outset: Dp, width: Dp, corner: Dp, alpha: Float) {
    // A stroke is drawn to both sides of its line.
    val inset = (width / 2 - outset).toPx()
    drawRoundRect(
        color = Color.White.copy(alpha = alpha),
        topLeft = Offset(inset, inset),
        size = Size(size.width - inset * 2, size.height - inset * 2),
        cornerRadius = CornerRadius((corner - width / 2).toPx()),
        style = Stroke(width.toPx()),
    )
}

@Composable
private fun PictureLabel(text: String, modifier: Modifier, icon: ImageVector? = null) {
    Row(
        modifier = modifier
            .padding(5.dp)
            .background(Color.Black.copy(alpha = 0.76f), RoundedCornerShape(3.5.dp))
            .padding(horizontal = 4.5.dp, vertical = 1.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(10.dp))
        Text(
            text = text,
            style = TvPlayerType.CardDetail.copy(
                fontSize = 11.6.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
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
    val ink = if (isFocused) Color.Black else Color.White
    Column(
        modifier = focus
            .size(PictureCardSize)
            .givesWay(interaction.collectIsPressedAsState())
            // Around the picture too, which the white behind it doesn't reach.
            .playerCard(isFocused, isCurrent = false, focusBorder = 2.5.dp)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = listOfNotNull(mark, title.ifBlank { null }, runtime).joinToString(", ") },
    ) {
        Box(Modifier.fillMaxWidth().height(80.dp).clearAndSetSemantics {}.background(PictureRest), content = picture)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 5.5.dp, end = 8.dp, top = 4.5.dp).height(15.dp).clearAndSetSemantics {},
        ) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
            Text(
                text = mark.orEmpty(),
                style = TvPlayerType.CardTitle.copy(color = ink, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 3.dp, end = 4.dp),
            )
            if (runtime != null) Text(text = runtime, style = TvPlayerType.CardDetail.copy(color = ink.copy(alpha = DETAIL_ALPHA)), maxLines = 1)
        }
        TvRollingText(
            text = title,
            style = TvPlayerType.CardTitle.copy(color = ink),
            lines = 2,
            rolling = isFocused,
            modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 2.dp).clearAndSetSemantics {},
        )
    }
}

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
    val ink = if (isFocused) Color.Black else Color.White
    val detail = TvPlayerType.CardDetail.copy(color = ink.copy(alpha = DETAIL_ALPHA))
    Column(
        modifier = focus
            .size(TextCardSize)
            .givesWay(interaction.collectIsPressedAsState())
            .playerCard(isFocused, isCurrent = caption != null)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = listOfNotNull(title, time, caption).joinToString(", ")
                selected = caption != null
            }
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.clearAndSetSemantics {}) {
            Text(text = time, style = detail, maxLines = 1, modifier = Modifier.weight(1f))
            if (caption != null) Text(text = caption, style = detail, maxLines = 1)
        }
        TvRollingText(
            text = title,
            style = TvPlayerType.CardName.copy(color = ink),
            lines = 4,
            rolling = isFocused,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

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
    val detail = TvPlayerType.CardDetail.copy(fontSize = 12.8.sp, lineHeight = 15.3.sp, color = Color.White.copy(alpha = DETAIL_ALPHA))
    val fact = TvPlayerType.ControlLabel.copy(color = Color.White, fontFeatureSettings = "tnum")
    Row(
        modifier = focus
            .then(modifier)
            .reachesOut(InfoReach)
            .background(if (isFocused) Color.White.copy(alpha = 0.13f) else Color.Transparent, CardShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClickLabel = hint, onClick = onClick)
            .semantics(mergeDescendants = true) { role = Role.Button }
            .padding(horizontal = InfoReach, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(35.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (!overview.isNullOrBlank()) {
                Text(
                    text = overview,
                    style = TvPlayerType.CardName.copy(
                        color = Color.White.copy(alpha = 0.86f), lineHeight = 21.sp, fontWeight = FontWeight.Normal,
                    ),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (time != null) Text(text = time, style = detail, maxLines = 1)
                Text(text = hint, style = detail, modifier = Modifier.graphicsLayer { alpha = if (isFocused) 1f else 0f })
            }
        }
        Column(modifier = Modifier.width(380.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            facts.forEach { (label, value) ->
                Row(horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                    Text(text = label, style = fact.copy(color = Color.White.copy(alpha = 0.66f), fontWeight = FontWeight.Normal), maxLines = 1)
                    Text(
                        text = value,
                        style = fact.copy(fontWeight = FontWeight.Medium, textAlign = LocalLayoutDirection.current.endTextAlign),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private val InfoReach = 10.dp

/** Wider than its place by [reach] on either side: the text lines up with the row's title, and the wash goes past it. */
private fun Modifier.reachesOut(reach: Dp): Modifier = layout { measurable, constraints ->
    val by = reach.roundToPx()
    val placeable = measurable.measure(constraints.offset(horizontal = by * 2))
    layout(placeable.width - by * 2, placeable.height) { placeable.place(-by, 0) }
}

/** "Now playing" for the chapter under the playhead, as TalkBack says it. */
@Composable
internal fun tvNowPlayingLabel(): String = stringResource(CommonR.string.player_chapters_nowPlaying)

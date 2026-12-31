package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.livetv.LiveAction
import org.siloserver.silo.common.livetv.LivePlaceholder
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.MarkedTitle
import org.siloserver.silo.common.livetv.detailCell
import org.siloserver.silo.common.livetv.rowsOnScreen
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.livetv.GUIDE_SHIFT_MS
import org.siloserver.silo.livetv.GUIDE_STEP_MS
import org.siloserver.silo.livetv.GuideBlock
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.GuidePlace
import org.siloserver.silo.livetv.GuideRow
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.clampGuideView
import org.siloserver.silo.livetv.guideBlocks
import org.siloserver.silo.livetv.step
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.ui.theme.DarkBackground
import org.siloserver.silo.tv.ui.theme.DarkOutline
import org.siloserver.silo.tv.ui.theme.DarkSurfaceElevated
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent
import org.siloserver.silo.tv.ui.theme.SelectedContainer
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.SiloSecondaryText
import org.siloserver.silo.tv.ui.theme.inLayout

// One minute of the guide on a TV: half an hour is 150 dp, so the grid shows
// about two and a half hours beside the channel column.
private val MinuteWidth = 5.dp

// Programs shorter than this are too narrow to read or to stop on one by one.
private const val MIN_BLOCK_MS = 5 * 60_000L
private val ChannelColumnWidth = 184.dp

// This much of a cell must be in view for its program's picture to stand beside its title.
private val ThumbnailMinWidth = 270.dp

// This much must be in view for a program's mark to stand beside its title and leave the title room.
private val MarkMinWidth = 180.dp

// A slice narrower than this has no room for a word of its title.
private val LabelMinWidth = 64.dp
private val RulerHeight = 40.dp
private val BaseRowHeight = 45.dp

/**
 * Where the remote is in the grid: a row, and in it a time or the channel
 * itself. It is a place and not a cell, so it stays when the cell under it is
 * read again, when the half hour turns, when hours or rows arrive, and while
 * focus is in the menu or the player.
 */
@Stable
internal class TvGuideFocus(row: Int, place: GuidePlace, onChannel: Boolean) {
    var row by mutableIntStateOf(row)
    var place by mutableStateOf(place)
    var onChannel by mutableStateOf(onChannel)

    /** The time the viewer left for a search, to come back to with their channel. */
    private var beforeSearch: GuidePlace? = null

    fun searchOpened() {
        beforeSearch = place
        toNow()
    }

    fun searchClosed() {
        beforeSearch?.let { place = it }
        beforeSearch = null
    }

    fun toNow() {
        place = GuidePlace()
        onChannel = false
    }

    companion object {
        val Saver = listSaver<TvGuideFocus, Any?>(
            save = {
                val before = it.beforeSearch
                listOf(it.row, it.place.timeMs, it.place.viewStartMs, it.onChannel, before != null, before?.timeMs, before?.viewStartMs)
            },
            restore = {
                TvGuideFocus(it[0] as Int, GuidePlace(it[1] as Long?, it[2] as Long?), it[3] as Boolean).apply {
                    if (it[4] as Boolean) beforeSearch = GuidePlace(it[5] as Long?, it[6] as Long?)
                }
            },
        )
    }
}

@Composable
internal fun rememberTvGuideFocus(): TvGuideFocus =
    rememberSaveable(saver = TvGuideFocus.Saver) { TvGuideFocus(0, GuidePlace(), false) }

/**
 * The time grid. It is one stop for the remote: the grid holds focus and
 * moves [focus] itself, so no press depends on what happens to be drawn and a
 * held key crosses rows faster than they load. Every cell still has its own
 * words and actions for a screen reader.
 */
@Composable
internal fun TvGuideGrid(
    guide: ListWindow<GuideRow>,
    focus: TvGuideFocus,
    listState: LazyListState,
    /** Holds the remote's focus while it is in the grid. */
    claim: TvFocusClaim,
    nowFocus: TvFocusClaim,
    nowMs: Long,
    format: LiveTvFormat,
    /** The rows and the time on screen, and the row the remote is on. */
    onLook: (first: Int, last: Int, fromMs: Long, toMs: Long, anchor: Int) -> Unit,
    onNow: () -> Unit,
    onUpFromTop: () -> Unit,
    onWatch: (TvChannel) -> Unit,
    onDetails: (TvChannel, GuideCell) -> Unit,
) {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val pxPerMs = with(density) { MinuteWidth.toPx() } / 60_000f
    val rowHeight = BaseRowHeight * density.fontScale.coerceIn(1f, 1.6f)
    val rowPx = with(density) { rowHeight.toPx() }
    val channelWidth = ChannelColumnWidth * density.fontScale.coerceIn(1f, 1.5f)
    val scope = rememberCoroutineScope()
    val row = focus.row.coerceIn(0, (guide.total - 1).coerceAtLeast(0))

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportPx = with(density) { (maxWidth - channelWidth).toPx() }.coerceAtLeast(1f)
        val viewMs = (viewportPx / pxPerMs).toLong()
        val viewStartMs = focus.place.viewStartAt(nowMs)

        val strip = remember { StripPlace(viewStartMs) }
        LaunchedEffect(viewStartMs) { strip.goTo(viewStartMs, viewMs, pxPerMs, viewportPx) }
        // The time at the left edge as it is drawn.
        val edgeMs = remember(pxPerMs) { { strip.laidOutMs - (strip.slidePx / pxPerMs).toLong() } }

        // The row the remote is on is kept in view. A held key outruns an animation; then the list jumps along.
        LaunchedEffect(row, guide.total > 0) {
            val layout = listState.layoutInfo
            val height = layout.viewportSize.height - layout.afterContentPadding
            val top = (row - listState.firstVisibleItemIndex) * rowPx - listState.firstVisibleItemScrollOffset
            val by = if (top < 0) top else (top + rowPx - height).coerceAtLeast(0f)
            when {
                height <= 0 || by == 0f -> Unit
                // Large text leaves room for few rows: the row goes to the edge it came from, whole.
                abs(by) > rowPx * LONG_WAY_ROWS -> {
                    val fit = (height / rowPx).toInt().coerceAtLeast(1)
                    listState.scrollToItem(if (by < 0) row else (row - fit + 1).coerceAtLeast(0))
                }
                abs(by) > rowPx * 1.5f -> listState.scrollBy(by)
                else -> listState.animateScrollBy(by)
            }
        }
        val looked by rememberUpdatedState(Triple(viewStartMs, viewMs, row))
        LaunchedEffect(listState, onLook) {
            snapshotFlow { listState.rowsOnScreen?.let { it to looked } }.filterNotNull().distinctUntilChanged()
                .collect { (rows, look) ->
                    val (from, span, at) = look
                    onLook(rows.first, rows.last, from, from + span, at.coerceIn(rows.first, rows.last))
                }
        }

        fun act(at: GuideRow, block: GuideBlock?) {
            val onAir = block != null && nowMs in block.startMs until block.endMs
            if (block == null || onAir && (!block.empty || at.channel.mode == "live")) onWatch(at.channel)
            else onDetails(at.channel, block.detailCell(nowMs))
        }

        fun blocksOf(at: GuideRow?) = at?.let { guideBlocks(it.cells, MIN_BLOCK_MS) }.orEmpty()

        fun focusedBlock(at: GuideRow): GuideBlock? =
            if (focus.onChannel) null else focus.place.timeAt(nowMs).let { ms -> blocksOf(at).firstOrNull { ms in it.startMs until it.endMs } }

        // Select acts when it is let go, unless it was held, which opens the details.
        val select = remember { SelectPress() }
        fun onKey(event: KeyEvent): Boolean {
            val down = event.type == KeyEventType.KeyDown
            // Several presses can arrive in one frame: each goes on from where the last one left the remote.
            val on = focus.row.coerceIn(0, guide.total - 1)
            val at = guide[on]
            val along = when (event.key.inLayout(layoutDirection)) {
                Key.DirectionRight -> 1
                Key.DirectionLeft -> -1
                else -> 0
            }
            when {
                along != 0 -> if (down) {
                    if (focus.onChannel) {
                        if (along > 0) focus.toNow()
                    } else {
                        val next = focus.place.step(blocksOf(at), along, nowMs, viewMs)
                        // A held key stops at Now. The channel beside it takes a press of its own.
                        if (next != null) focus.place = next else if (event.nativeKeyEvent.repeatCount == 0) focus.onChannel = true
                    }
                }
                event.key == Key.DirectionDown -> if (down) focus.row = (on + 1).coerceAtMost(guide.total - 1)
                event.key == Key.DirectionUp -> if (down) {
                    if (on > 0) focus.row = on - 1 else scope.launch { nowFocus.claim() }
                }
                event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter ->
                    when (select.on(down, event.nativeKeyEvent.repeatCount)) {
                        SelectPress.Result.Click -> if (at != null && (focus.onChannel || focusedBlock(at) != null)) act(at, focusedBlock(at))
                        SelectPress.Result.Hold -> if (at != null) openDetails(at, focusedBlock(at) ?: blocksOf(at).nowOrFirst(nowMs), nowMs, onDetails)
                        null -> Unit
                    }
                event.key == Key.Menu -> if (!down && at != null) {
                    openDetails(at, focusedBlock(at) ?: blocksOf(at).nowOrFirst(nowMs), nowMs, onDetails)
                }
                else -> return false
            }
            return true
        }

        val channelColumnPx = with(density) { channelWidth.toPx() }
        Column(
            Modifier.fillMaxSize().drawWithContent {
                // The now-line passes behind the programs and shows between them, so it never crosses a title.
                val x = channelColumnPx + (nowMs - edgeMs()) * pxPerMs
                val shown = x in channelColumnPx..size.width
                val lineX = if (layoutDirection == LayoutDirection.Rtl) size.width - x else x
                val top = RulerHeight.toPx()
                if (shown) {
                    val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()
                    val bottom = minOf(size.height, top + (last?.let { it.offset + it.size } ?: 0))
                    drawLine(Color(0xD9FF4556), Offset(lineX, top), Offset(lineX, bottom), strokeWidth = 2.dp.toPx())
                }
                drawContent()
                if (shown) drawCircle(Color(0xFFFF4556), 4.dp.toPx(), Offset(lineX, top - 4.dp.toPx()))
            },
        ) {
            Ruler(edgeMs, viewMs, pxPerMs, nowMs, format, channelWidth) {
                TimeMenu(
                    nowFocus = nowFocus,
                    onUp = onUpFromTop,
                    // Down goes back to the row and the time the viewer left.
                    onDown = { scope.launch { claim.claim() } },
                    onChoose = { direction ->
                        if (direction == 0) onNow() else {
                            val view = clampGuideView(viewStartMs + direction * GUIDE_SHIFT_MS, viewMs, nowMs)
                            focus.place = GuidePlace(view, view)
                            focus.onChannel = false
                        }
                        scope.launch { claim.claim() }
                    },
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().then(claim.modifier).onKeyEvent(::onKey).focusable(),
                contentPadding = PaddingValues(bottom = 48.dp),
                userScrollEnabled = false,
            ) {
                items(guide.total) { index ->
                    val shown = guide[index]
                    val here = claim.focused && index == row
                    Row(
                        Modifier.fillMaxWidth().height(rowHeight).padding(vertical = 2.dp)
                            .alpha(if (shown?.channel?.cannotPlay == true && !here) .55f else 1f),
                    ) {
                        if (shown == null) {
                            LoadingRow(here, channelWidth)
                            return@Row
                        }
                        ChannelHeader(
                            shown.channel, format, focused = here && focus.onChannel,
                            onWatch = { onWatch(shown.channel) },
                            modifier = Modifier.width(channelWidth),
                        )
                        BlockStrip(
                            row = shown,
                            focusedMs = if (here && !focus.onChannel) focus.place.timeAt(nowMs) else null,
                            pxPerMs = pxPerMs,
                            strip = strip,
                            viewportPx = viewportPx,
                            nowMs = nowMs,
                            format = format,
                            onSelect = { block -> act(shown, block) },
                            onDetails = { block -> onDetails(shown.channel, block.detailCell(nowMs)) },
                        )
                    }
                }
            }
        }
    }
}

// Farther than this many rows the list jumps instead of scrolling past them.
private const val LONG_WAY_ROWS = 4

private fun List<GuideBlock>.nowOrFirst(nowMs: Long): GuideBlock? = firstOrNull { nowMs in it.startMs until it.endMs } ?: firstOrNull()

private fun openDetails(row: GuideRow, block: GuideBlock?, nowMs: Long, onDetails: (TvChannel, GuideCell) -> Unit) {
    if (block != null) onDetails(row.channel, block.detailCell(nowMs))
}

/** Tells a press of Select from a hold, the way the TV buttons do: the first repeat is the hold. */
private class SelectPress {
    enum class Result { Click, Hold }

    private var pressed = false

    fun on(down: Boolean, repeat: Int): Result? = when {
        down && repeat == 0 -> null.also { pressed = true }
        down -> if (pressed) Result.Hold.also { pressed = false } else null
        pressed -> Result.Click.also { pressed = false }
        else -> null
    }
}

/** Now, and the ways to earlier and later hours. */
@Composable
private fun TimeMenu(
    nowFocus: TvFocusClaim,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onChoose: (direction: Int) -> Unit,
    modifier: Modifier,
) {
    var open by remember { mutableStateOf(false) }
    LiveAction(
        stringResource(CommonR.string.tv_guide_now),
        nowFocus.modifier.then(modifier).onPreviewKeyEvent { event ->
            val action = when (event.key) {
                Key.DirectionDown -> onDown
                Key.DirectionUp -> onUp
                else -> return@onPreviewKeyEvent false
            }
            if (event.type == KeyEventType.KeyDown) action()
            true
        },
        icon = Icons.Rounded.Schedule, tv = true, showLabel = true, showChevron = true, compact = true,
    ) { open = true }
    if (!open) return
    val first = remember { TvFocusClaim() }
    TvGuideMenu(onDismiss = { open = false }) {
        fun choose(direction: Int) {
            open = false
            onChoose(direction)
        }
        TvPanelRow(stringResource(CommonR.string.tv_guide_now), { choose(0) }, first.modifier, icon = Icons.Rounded.Schedule)
        TvPanelRow(stringResource(CommonR.string.tv_guide_earlier), { choose(-1) }, icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft)
        TvPanelRow(stringResource(CommonR.string.tv_guide_later), { choose(1) }, icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight)
        TvPanelRow(stringResource(CommonR.string.common_cancel), { open = false }, icon = Icons.Rounded.Close)
        LaunchedEffect(Unit) { first.claim() }
    }
}

@Composable
private fun Ruler(
    edgeMs: () -> Long,
    viewMs: Long,
    pxPerMs: Float,
    nowMs: Long,
    format: LiveTvFormat,
    channelWidth: Dp,
    controls: @Composable RowScope.() -> Unit,
) {
    val ticks by remember(edgeMs, viewMs) {
        derivedStateOf {
            val first = edgeMs().floorDiv(GUIDE_STEP_MS)
            (first..first + viewMs / GUIDE_STEP_MS + 1).map { it * GUIDE_STEP_MS }
        }
    }
    // The first label in full view carries the day while the viewer browses another one.
    val firstShown by remember(edgeMs) { derivedStateOf { (edgeMs() + GUIDE_STEP_MS - 1).floorDiv(GUIDE_STEP_MS) * GUIDE_STEP_MS } }
    Row(modifier = Modifier.fillMaxWidth().height(RulerHeight)) {
        Row(Modifier.width(channelWidth), horizontalArrangement = Arrangement.spacedBy(4.dp)) { controls() }
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            val labelLimit = constraints.maxWidth.toFloat()
            ticks.forEach { tick ->
                key(tick) {
                    val day = !format.sameDay(tick, tick - GUIDE_STEP_MS) || tick == firstShown && !format.sameDay(nowMs, tick)
                    Text(
                        text = if (day) format.day(tick) + " · " + format.time(tick) else format.time(tick),
                        fontSize = 14.sp,
                        color = SiloSecondaryText,
                        maxLines = 1,
                        modifier = Modifier.drawWithContent {
                            val left = (tick - edgeMs()) * pxPerMs
                            if (left >= -1f && left + size.width <= labelLimit) drawContent()
                        }
                            .offset { IntOffset(((tick - edgeMs()) * pxPerMs).roundToInt(), 0) }.padding(start = 8.dp, top = 7.dp),
                    )
                }
            }
        }
    }
}

/** A row whose channel is still being read can be stood on and passed like any other. */
@Composable
private fun LoadingRow(focused: Boolean, channelWidth: Dp) {
    val loading = stringResource(CommonR.string.tv_guide_loading)
    Row(
        Modifier.fillMaxSize().semantics {
            contentDescription = loading
            if (focused) this.focused = true
        },
    ) {
        LivePlaceholder(Modifier.width(channelWidth).fillMaxHeight().padding(end = 6.dp))
        Box(Modifier.weight(1f).fillMaxHeight()) {
            LivePlaceholder(Modifier.fillMaxSize())
            if (focused) Box(Modifier.fillMaxSize().border(2.dp, Color.White, RoundedCornerShape(8.dp)))
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ChannelHeader(
    channel: TvChannel, format: LiveTvFormat, focused: Boolean, onWatch: () -> Unit, modifier: Modifier,
) {
    val unplayable = stringResource(CommonR.string.tv_live_unplayable)
    val spoken = listOfNotNull(
        format.channelSpoken(channel), unplayable.takeIf { channel.cannotPlay },
    ).joinToString(", ")
    val color = if (focused) FocusedContent else SiloOnSurface
    Row(
        modifier = modifier
            .fillMaxHeight()
            .padding(end = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (focused) FocusedContainer else Color.Transparent)
            .clearAndSetSemantics {
                contentDescription = spoken
                heading()
                role = Role.Button
                if (focused) this.focused = true
                onClick { onWatch(); true }
            }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LiveTvChannelTile(channel, size = 28.dp, modifier = Modifier.padding(end = 8.dp))
        Column(Modifier.weight(1f)) {
            val above = if (channel.cannotPlay) unplayable else channel.number?.takeIf { it.isNotBlank() }
            if (above != null) Text(
                above, fontSize = 14.sp, lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = color.copy(alpha = .78f),
            )
            Text(
                channel.name, fontSize = 14.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold, color = color,
                maxLines = if (above == null) 2 else 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (channel.favorite) Icon(Icons.Rounded.Star, null, Modifier.size(14.dp), tint = if (focused) Color(0xFF885400) else Color(0xFFFBBF24))
    }
}

/**
 * Where the programs of every row are. Rows are laid out once, at the time the viewer went to, and drawn on
 * their way there: a frame of the slide only moves them. Laying every title out again in each frame is too
 * slow for a TV.
 */
@Stable
private class StripPlace(startMs: Long) {
    /** The time at the left edge the rows are laid out for. */
    var laidOutMs by mutableLongStateOf(startMs)
        private set

    /** Programs a screen before and after this time are composed. It follows when the slide is over. */
    var composedMs by mutableLongStateOf(startMs)
        private set

    /** How far from their place the rows are drawn. */
    var slidePx by mutableFloatStateOf(0f)
        private set

    /** How far that was when the slide began: what it passes is laid out too. */
    var fromPx by mutableFloatStateOf(0f)
        private set

    suspend fun goTo(startMs: Long, viewMs: Long, pxPerMs: Float, viewportPx: Float) {
        val shiftMs = startMs - laidOutMs
        if (abs(startMs - composedMs) > viewMs) composedMs = startMs
        laidOutMs = startMs
        val from = if (abs(shiftMs) < GUIDE_SHIFT_MS * 2) (slidePx + shiftMs * pxPerMs).coerceIn(-viewportPx, viewportPx) else 0f
        fromPx = from
        slidePx = from
        if (from != 0f) animate(1f, 0f) { left, _ -> slidePx = from * left }
        slidePx = 0f
        fromPx = 0f
        composedMs = startMs
    }
}

/** One row's programs. Only the blocks near the viewport are composed. */
@Composable
private fun RowScope.BlockStrip(
    row: GuideRow,
    /** The time the remote is at, when it is on this row's programs. */
    focusedMs: Long?,
    pxPerMs: Float,
    strip: StripPlace,
    viewportPx: Float,
    nowMs: Long,
    format: LiveTvFormat,
    onSelect: (GuideBlock) -> Unit,
    onDetails: (GuideBlock) -> Unit,
) {
    val blocks = remember(row.cells) { guideBlocks(row.cells, MIN_BLOCK_MS) }
    val viewMs = (viewportPx / pxPerMs).toLong()
    val visible by remember(blocks, viewMs, strip) {
        derivedStateOf {
            val at = strip.composedMs
            val first = blocks.indexOfFirst { it.endMs > at - viewMs }
            val last = blocks.indexOfLast { it.startMs < at + 2 * viewMs }
            if (first < 0) IntRange.EMPTY else first..last
        }
    }
    val toRight = LocalLayoutDirection.current == LayoutDirection.Ltr
    Box(
        Modifier.weight(1f).fillMaxHeight().clipToBounds()
            .graphicsLayer { translationX = if (toRight) strip.slidePx else -strip.slidePx },
    ) {
        // Hours that are still being read, before or after those held. The remote can be there already.
        val unreadFocus = focusedMs != null && focusedMs !in row.startMs until row.endMs
        val unread by remember(row.startMs, row.endMs, viewMs, pxPerMs, strip) {
            derivedStateOf {
                val slidMs = (strip.fromPx / pxPerMs).toLong()
                strip.laidOutMs - maxOf(slidMs, 0) < row.startMs || strip.laidOutMs - minOf(slidMs, 0) + viewMs > row.endMs
            }
        }
        if (unread) Box(
            Modifier.fillMaxSize().layout { measurable, constraints ->
                // As wide as what the slide passes, not only what it ends on.
                val first = minOf(-strip.fromPx, 0f).roundToInt()
                val last = constraints.maxWidth + maxOf(-strip.fromPx, 0f).roundToInt()
                val from = ((row.endMs - strip.laidOutMs) * pxPerMs).roundToInt().coerceIn(first, last)
                val to = ((row.startMs - strip.laidOutMs) * pxPerMs).roundToInt().coerceIn(first, last)
                val (left, right) = if (from < last) from to last else first to to
                val span = measurable.measure(Constraints.fixed((right - left).coerceAtLeast(0), constraints.maxHeight))
                layout(constraints.maxWidth, constraints.maxHeight) { span.placeRelative(left, 0) }
            },
        ) {
            LivePlaceholder(Modifier.fillMaxSize().padding(horizontal = 1.dp))
            if (unreadFocus) Box(Modifier.fillMaxSize().border(2.dp, Color.White, RoundedCornerShape(8.dp)))
        }
        visible.forEach { index ->
            val block = blocks.getOrNull(index) ?: return@forEach
            key(block.key) {
                GuideBlockCell(
                    channel = row.channel,
                    block = block,
                    focused = focusedMs != null && focusedMs in block.startMs until block.endMs,
                    pxPerMs = pxPerMs,
                    strip = strip,
                    viewportPx = viewportPx,
                    nowMs = nowMs,
                    format = format,
                    onSelect = { onSelect(block) },
                    onDetails = { onDetails(block) },
                )
            }
        }
    }
}

/** One program, run of short programs, or stretch of empty time. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun GuideBlockCell(
    channel: TvChannel,
    block: GuideBlock,
    focused: Boolean,
    pxPerMs: Float,
    strip: StripPlace,
    viewportPx: Float,
    nowMs: Long,
    format: LiveTvFormat,
    onSelect: () -> Unit,
    onDetails: () -> Unit,
) {
    val density = LocalDensity.current
    val widthPx = (block.endMs - block.startMs) * pxPerMs
    val width = with(density) { widthPx.toDp() }
    val onNow = nowMs in block.startMs until block.endMs
    val description = format.cellDescription(channel, block, nowMs)
    val details = stringResource(CommonR.string.tv_menu_details)
    val shape = RoundedCornerShape(8.dp)
    val art = block.single?.let { it.summary?.backdropUrl?.takeIf(String::isNotBlank) ?: it.program?.imageUrl?.takeIf(String::isNotBlank) }
    // A picture that is gone gives its room back to the title.
    var artFailed by remember(art) { mutableStateOf(false) }
    val artPx = with(density) { ThumbnailMinWidth.toPx() }
    val showsArt by remember(block, pxPerMs, viewportPx, strip, artPx) {
        derivedStateOf {
            val left = (block.startMs - strip.laidOutMs) * pxPerMs
            minOf(left + widthPx, viewportPx) - maxOf(left, 0f) >= artPx
        }
    }
    val markPx = with(density) { (MarkMinWidth * fontScale.coerceAtLeast(1f)).toPx() }
    val marked by remember(block, pxPerMs, viewportPx, strip, markPx) {
        derivedStateOf {
            val left = (block.startMs - strip.laidOutMs) * pxPerMs
            minOf(left + widthPx, viewportPx) - maxOf(left, 0f) >= markPx
        }
    }
    val color = when {
        focused -> FocusedContent
        block.empty -> SiloSecondaryText
        else -> SiloOnSurface
    }
    Box(
        modifier = Modifier
            .offset { IntOffset(((block.startMs - strip.laidOutMs) * pxPerMs).roundToInt(), 0) }
            // A program can be wider than the screen: its width is
            // its length, not what the row has room for.
            .wrapContentWidth(Alignment.Start, unbounded = true)
            .width(width)
            .fillMaxHeight()
            .padding(horizontal = 1.dp)
            .clip(shape)
            // The now-line passes behind a program, not through its title.
            .background(if (block.empty) Color.Transparent else DarkBackground)
            .background(
                when {
                    focused -> FocusedContainer
                    block.empty -> Color.Transparent
                    onNow -> SelectedContainer
                    else -> DarkSurfaceElevated
                },
            )
            // What is on now carries its channel's color.
            .border(1.dp, if (onNow && !block.empty) LiveTvChannelColors.accent(channel).copy(alpha = 0.7f) else DarkOutline, shape)
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
                if (focused) this.focused = true
                onClick { onSelect(); true }
                onLongClick(details) { onDetails(); true }
            },
    ) {
        if (width < LabelMinWidth) return@Box
        Row(
            modifier = Modifier
                // Measure the label only in the visible slice. Never leave a
                // suffix behind when the preceding program scrolls away.
                .layout { measurable, constraints ->
                    val view = viewportPx.roundToInt()
                    val start = ((block.startMs - strip.laidOutMs) * pxPerMs).roundToInt()
                    val inset = (-start).coerceIn(0, constraints.maxWidth)
                    val end = (view - start).coerceIn(inset, constraints.maxWidth)
                    val readable = end - inset >= LabelMinWidth.roundToPx()
                    // The slide begins with the program here. A title that could be read there fades on the way out.
                    val drawnStart = start + strip.fromPx
                    val wasInView = minOf(drawnStart + constraints.maxWidth, viewportPx) - maxOf(drawnStart, 0f)
                    val leaves = !readable && wasInView >= LabelMinWidth.toPx()
                    val room = if (readable) end - inset else minOf(constraints.maxWidth, view)
                    val label = if (readable || leaves) measurable.measure(constraints.copy(minWidth = 0, maxWidth = room)) else null
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        if (readable && start >= 0 && drawnStart >= 0) label?.placeRelative(0, 0)
                        // The title stays at the edge of the screen while its program slides past it.
                        else label?.placeRelativeWithLayer(0, 0) {
                            val slidePx = strip.slidePx
                            val atEdge = (-start - slidePx).coerceIn(0f, constraints.maxWidth.toFloat())
                            translationX = if (layoutDirection == LayoutDirection.Rtl) -atEdge else atEdge
                            if (leaves) alpha = (abs(slidePx) / LabelMinWidth.toPx()).coerceAtMost(1f)
                        }
                    }
                }
                .fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (art != null && !artFailed && showsArt) ThumbhashImage(
                url = art,
                thumbhash = block.single?.summary?.backdropThumbhash,
                contentDescription = null,
                onError = { artFailed = true },
                modifier = Modifier.padding(start = 5.dp).fillMaxHeight(0.84f).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)),
            )
            MarkedTitle(
                block.single?.program?.mark(onNow).takeIf { marked }, Modifier.padding(horizontal = 10.dp), color, size = 12,
            ) { modifier ->
                Text(
                    format.blockTitle(block),
                    modifier = modifier,
                    fontSize = 14.sp,
                    lineHeight = 17.sp,
                    fontWeight = if (block.empty) FontWeight.Normal else FontWeight.SemiBold,
                    color = color,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

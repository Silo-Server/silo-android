package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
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
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.zIndex
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import java.text.BreakIterator
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.livetv.GuideGlide
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.detailCell
import org.siloserver.silo.common.livetv.glideToTop
import org.siloserver.silo.common.livetv.prepareGlide
import org.siloserver.silo.common.livetv.rowsOnScreen
import org.siloserver.silo.common.livetv.text
import org.siloserver.silo.livetv.GUIDE_SHIFT_MS
import org.siloserver.silo.livetv.GUIDE_STEP_MS
import org.siloserver.silo.livetv.GuideBlock
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.GuideColor
import org.siloserver.silo.livetv.GuidePlace
import org.siloserver.silo.livetv.GuideRow
import org.siloserver.silo.livetv.ListWindow
import org.siloserver.silo.livetv.TvChannelColor
import org.siloserver.silo.livetv.guideBlocks
import org.siloserver.silo.livetv.guideGlideLimit
import org.siloserver.silo.livetv.guideNowViewStart
import org.siloserver.silo.livetv.step
import org.siloserver.silo.model.livetv.ProgramMark
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.tv.ui.theme.InterFamily
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.appleTvText
import org.siloserver.silo.tv.ui.theme.fromLayoutStart
import org.siloserver.silo.tv.ui.theme.inLayout
import org.siloserver.silo.tv.ui.theme.tvTextGrowth

// The sizes are half of those of Apple TV's guide, whose screen is 1920 points wide and not 960 dp.

// One minute of the guide on a TV: half an hour is 135 dp, so the grid shows
// more than two and a half hours beside the channel column.
private val MinuteWidth = 4.5.dp

// Programs shorter than this are too narrow to read or to stop on one by one.
private const val MIN_BLOCK_MS = 5 * 60_000L
private val ChannelColumnWidth = 170.dp
private val ChannelGap = 5.dp
private val HeaderInset = 4.dp
private val HeaderGap = 6.dp
private val HeaderTile = 30.dp
private val HeaderStar = 13.dp

// Around each cell: a program stands 3 dp from the next one, and 5 dp from the row below.
private val CellGapX = 1.5.dp
private val CellGapY = 2.5.dp
private val CellCorner = 6.dp
private val LabelInset = 7.dp

// A slice narrower than this has no room for a word of its title.
private val LabelMinWidth = 55.dp
private val RulerHeight = 22.dp
private val RulerGap = 4.dp
private val TickInset = 5.dp
private val BaseRowHeight = 42.dp

/** How much a cell with focus grows, as a part of its size. */
private const val FOCUS_GROWTH = .015f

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

    /** The rows and the hours are on their way to the first channel and to Now. */
    var gliding by mutableStateOf(false)

    /** Puts the hours the grid draws near Now. */
    internal var prepareHours: () -> Unit = {}

    /** Before the first rows are laid out: rows and hours farther away are not held any more. */
    fun startGlide(rows: LazyListState) {
        row = 0
        toNow()
        rows.prepareGlide()
        prepareHours()
        gliding = true
    }

    /** Closing the search does not go back to where it was opened. */
    fun forgetSearch() {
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
    /** The guide is to start over, and its first rows are being read. */
    waiting: Boolean,
    nowMs: Long,
    format: LiveTvFormat,
    /** The rows and the time on screen, and the row the remote is on. */
    onLook: (first: Int, last: Int, fromMs: Long, toMs: Long, anchor: Int) -> Unit,
    onUpFromTop: () -> Unit,
    /** The grid has glided to the first channel and to Now. */
    onStartedOver: () -> Unit,
    onWatch: (TvChannel) -> Unit,
    onDetails: (TvChannel, GuideCell) -> Unit,
    /** What the cells are tinted by. */
    color: GuideColor,
    /** The grid is drawn this much farther than the remote goes, to the edge of the screen. */
    overrun: Dp,
) {
    val density = LocalDensity.current
    val growth = tvTextGrowth()
    val layoutDirection = LocalLayoutDirection.current
    val pxPerMs = with(density) { MinuteWidth.toPx() } / 60_000f
    val rowHeight = BaseRowHeight * growth.coerceAtMost(1.6f)
    val rowPx = with(density) { rowHeight.toPx() }
    val channelWidth = ChannelColumnWidth * growth.coerceAtMost(1.5f)
    val rulerHeight = RulerHeight * growth
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val row = focus.row.coerceIn(0, (guide.total - 1).coerceAtLeast(0))

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportPx = with(density) { (maxWidth - channelWidth - overrun).toPx() }.coerceAtLeast(1f)
        val drawnPx = viewportPx + with(density) { overrun.toPx() }
        val viewMs = (viewportPx / pxPerMs).toLong()
        val drawnMs = (drawnPx / pxPerMs).toLong()
        val viewStartMs = focus.place.viewStartAt(nowMs)

        val strip = remember { StripPlace(viewStartMs) }
        LaunchedEffect(viewStartMs, focus.gliding) {
            if (!focus.gliding) strip.goTo(viewStartMs, viewMs, pxPerMs, viewportPx)
        }
        LaunchedEffect(focus.gliding) {
            if (!focus.gliding) return@LaunchedEffect
            try {
                coroutineScope {
                    launch { listState.glideToTop() }
                    launch { strip.goTo(viewStartMs, viewMs, pxPerMs, viewportPx, glide = true) }
                }
            } finally {
                focus.gliding = false
                onStartedOver()
            }
        }
        SideEffect { focus.prepareHours = { strip.prepareGlide(guideNowViewStart(nowMs), viewMs, pxPerMs) } }
        // The time at the left edge as it is drawn.
        val edgeMs = remember(pxPerMs) { { strip.laidOutMs - (strip.slidePx / pxPerMs).toLong() } }

        // The row the remote is on is kept in view. A held key outruns an animation; then the list jumps along.
        LaunchedEffect(row, guide.total > 0, focus.gliding) {
            if (focus.gliding) return@LaunchedEffect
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
                    if (on > 0) focus.row = on - 1 else onUpFromTop()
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
                // The now-line passes behind the programs, which let it through, so it never crosses a title.
                val x = channelColumnPx + (nowMs - edgeMs()) * pxPerMs
                val shown = x in channelColumnPx..size.width
                val lineX = if (layoutDirection == LayoutDirection.Rtl) size.width - x else x
                val rulerPx = rulerHeight.toPx()
                val top = rulerPx + RulerGap.toPx()
                if (shown) {
                    val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()
                    val bottom = minOf(size.height, top + (last?.let { it.offset + it.size } ?: 0))
                    drawLine(GuideRed.copy(alpha = .85f), Offset(lineX, top), Offset(lineX, bottom), strokeWidth = 1.5.dp.toPx())
                }
                drawContent()
                if (shown) {
                    val mark = Size(15.dp.toPx(), 3.5.dp.toPx())
                    val rtl = layoutDirection == LayoutDirection.Rtl
                    clipRect(left = if (rtl) 0f else channelColumnPx, right = if (rtl) size.width - channelColumnPx else size.width) {
                        drawRoundRect(
                            GuideRed, Offset(lineX - mark.width / 2, rulerPx - mark.height), mark, CornerRadius(mark.height / 2),
                        )
                    }
                }
            },
        ) {
            Ruler(edgeMs, drawnMs, pxPerMs, format, channelWidth, rulerHeight)
            Spacer(Modifier.height(RulerGap))
            // Only a wait long enough to notice is shown.
            val shade by animateFloatAsState(if (waiting) .6f else 1f, tween(200, delayMillis = if (waiting) 200 else 0), label = "waiting")
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = shade }.then(claim.modifier).onKeyEvent(::onKey).focusable(),
                contentPadding = PaddingValues(bottom = 48.dp),
                userScrollEnabled = false,
            ) {
                items(guide.total) { index ->
                    val shown = guide[index]
                    val here = claim.focused && index == row
                    Row(
                        Modifier.fillMaxWidth().height(rowHeight),
                    ) {
                        if (shown == null) {
                            LoadingRow(here, channelWidth)
                            return@Row
                        }
                        ChannelHeader(
                            shown.channel, format, measurer, channelWidth, focused = here && focus.onChannel,
                            onWatch = { onWatch(shown.channel) },
                            modifier = Modifier.width(channelWidth),
                        )
                        BlockStrip(
                            row = shown,
                            focusedMs = if (here && !focus.onChannel) focus.place.timeAt(nowMs) else null,
                            pxPerMs = pxPerMs,
                            strip = strip,
                            viewMs = viewMs,
                            drawnPx = drawnPx,
                            nowMs = nowMs,
                            format = format,
                            measurer = measurer,
                            color = color,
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

@Composable
private fun Ruler(
    edgeMs: () -> Long,
    viewMs: Long,
    pxPerMs: Float,
    format: LiveTvFormat,
    channelWidth: Dp,
    height: Dp,
) {
    val ticks by remember(edgeMs, viewMs) {
        derivedStateOf {
            val first = edgeMs().floorDiv(GUIDE_STEP_MS)
            (first..first + viewMs / GUIDE_STEP_MS + 1).map { it * GUIDE_STEP_MS }
        }
    }
    Row(modifier = Modifier.fillMaxWidth().height(height)) {
        Spacer(Modifier.width(channelWidth))
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            val labelLimit = constraints.maxWidth.toFloat()
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            ticks.forEach { tick ->
                key(tick) {
                    // Where a new day starts. The preview says which day a program is on.
                    val day = !format.sameDay(tick, tick - GUIDE_STEP_MS)
                    Box(
                        contentAlignment = Alignment.CenterStart,
                        modifier = Modifier.fillMaxHeight().offset { IntOffset(((tick - edgeMs()) * pxPerMs).roundToInt(), 0) }
                            .drawWithContent {
                                val left = (tick - edgeMs()) * pxPerMs
                                if (left >= -1f) drawRect(TickLine, Offset(if (rtl) size.width - .5.dp.toPx() else 0f, 0f), Size(.5.dp.toPx(), size.height))
                                // Never a part of a time, such as "PM" alone.
                                if (left >= -TickInset.toPx() && left + size.width <= labelLimit) drawContent()
                            },
                    ) {
                        Text(
                            text = when {
                                !day -> format.time(tick)
                                // No room for both in large text: the time is what is not cut.
                                tvTextGrowth() > 1f -> format.time(tick) + " " + format.day(tick)
                                else -> format.day(tick) + " " + format.time(tick)
                            },
                            fontSize = appleTvText(24),
                            fontWeight = FontWeight.Medium,
                            color = Color.White.copy(alpha = .75f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = GuideText.fromLayoutStart(),
                            modifier = Modifier.widthIn(max = MinuteWidth * 30).padding(start = TickInset),
                        )
                    }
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
        GuidePlaceholder(Modifier.width(channelWidth).padding(end = ChannelGap), if (focused) .3f else .06f)
        GuidePlaceholder(Modifier.weight(1f), if (focused) .2f else .06f)
    }
}

/** Stands where cells will be. */
@Composable
private fun GuidePlaceholder(modifier: Modifier, alpha: Float) = Spacer(
    modifier.fillMaxHeight().padding(vertical = CellGapY).drawBehind { drawCell(Color.White.copy(alpha = alpha)) },
)

/** A cell's fill, without the [cut] at its start. One with focus is a little larger, which only its fill shows. */
private fun DrawScope.drawCell(color: Color, focused: Boolean = false, cut: Float = 0f) {
    val width = size.width - cut
    val x = if (focused) width * FOCUS_GROWTH / 2 else 0f
    val y = if (focused) size.height * FOCUS_GROWTH / 2 else 0f
    drawRoundRect(
        color, Offset(-x + if (layoutDirection == LayoutDirection.Rtl) 0f else cut, -y), Size(width + 2 * x, size.height + 2 * y), CornerRadius(CellCorner.toPx()),
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ChannelHeader(
    channel: TvChannel, format: LiveTvFormat, measurer: TextMeasurer, width: Dp, focused: Boolean, onWatch: () -> Unit, modifier: Modifier,
) {
    val unplayable = stringResource(CommonR.string.tv_live_unplayable)
    val spoken = listOfNotNull(
        format.channelSpoken(channel), unplayable.takeIf { channel.cannotPlay },
    ).joinToString(", ")
    val color = if (focused) Color.Black else SiloOnSurface
    val density = LocalDensity.current
    val name = remember(measurer, channel.name, channel.favorite, width, density) {
        val beside = HeaderInset * 2 + HeaderTile + HeaderGap + if (channel.favorite) HeaderStar + HeaderGap else 0.dp
        val room = with(density) { (width - ChannelGap - beside).toPx() }
        CellTitle.shrunk(measurer.scaleFor(channel.name, room, .82f, density))
    }
    Row(
        modifier = modifier
            .fillMaxHeight()
            .padding(end = ChannelGap).padding(vertical = CellGapY)
            .drawBehind { if (focused) drawCell(Color.White, focused = true) }
            .clearAndSetSemantics {
                contentDescription = spoken
                heading()
                role = Role.Button
                if (focused) this.focused = true
                onClick { onWatch(); true }
            }
            // The preview says why once the row has focus.
            .then(if (channel.cannotPlay && !focused) Modifier.alpha(.45f) else Modifier)
            .padding(horizontal = HeaderInset),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(HeaderGap),
    ) {
        LiveTvChannelTile(channel, size = HeaderTile, guide = true)
        Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            val number = channel.number?.takeIf { it.isNotBlank() }
            if (number != null) Text(
                number, fontSize = appleTvText(23), lineHeight = appleTvText(27), fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = color.copy(alpha = if (focused) .7f else .6f), style = GuideText.fromLayoutStart(),
            )
            Text(
                channel.name, color = color,
                maxLines = if (number == null) 2 else 1, overflow = TextOverflow.Ellipsis, style = name.fromLayoutStart(),
            )
        }
        if (channel.favorite) Icon(Icons.Rounded.Star, null, Modifier.size(HeaderStar), tint = if (focused) Color.Black else Color(0xFFFFD60A))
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

    /**
     * How much of a program from [startMs] is left out of its cell. The view of what is on now begins with the half
     * hour, [nowViewMs], and so do the cells of what began before it. In any other view, and where a slide passes that
     * time, they go on past the edge.
     */
    fun cutPx(startMs: Long, nowViewMs: Long, pxPerMs: Float): Float =
        if (startMs < nowViewMs && laidOutMs == nowViewMs && fromPx <= 0f) (nowViewMs - startMs) * pxPerMs else 0f

    /** The rows are laid out where a glide ends, and drawn where it begins: no farther than the hours read reach. */
    fun prepareGlide(startMs: Long, viewMs: Long, pxPerMs: Float) {
        val limit = guideGlideLimit(viewMs)
        slidePx += (startMs - laidOutMs) * pxPerMs
        slidePx = slidePx.coerceIn(-limit * pxPerMs, limit * pxPerMs)
        fromPx = slidePx
        laidOutMs = startMs
        composedMs = startMs
    }

    suspend fun goTo(startMs: Long, viewMs: Long, pxPerMs: Float, viewportPx: Float, glide: Boolean = false) {
        val shiftMs = startMs - laidOutMs
        if (abs(startMs - composedMs) > viewMs) composedMs = startMs
        laidOutMs = startMs
        val from = if (abs(shiftMs) < GUIDE_SHIFT_MS * 2) (slidePx + shiftMs * pxPerMs).coerceIn(-viewportPx, viewportPx) else 0f
        fromPx = from
        slidePx = from
        if (from != 0f) animate(1f, 0f, animationSpec = if (glide) GuideGlide else spring()) { left, _ -> slidePx = from * left }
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
    /** How much of the row the remote uses, and how much is drawn. */
    viewMs: Long,
    drawnPx: Float,
    nowMs: Long,
    format: LiveTvFormat,
    measurer: TextMeasurer,
    color: GuideColor,
    onSelect: (GuideBlock) -> Unit,
    onDetails: (GuideBlock) -> Unit,
) {
    val blocks = remember(row.cells) { guideBlocks(row.cells, MIN_BLOCK_MS) }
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
        val drawnMs = (drawnPx / pxPerMs).toLong()
        val unread by remember(row.startMs, row.endMs, drawnMs, pxPerMs, strip) {
            derivedStateOf {
                val slidMs = (strip.fromPx / pxPerMs).toLong()
                strip.laidOutMs - maxOf(slidMs, 0) < row.startMs || strip.laidOutMs - minOf(slidMs, 0) + drawnMs > row.endMs
            }
        }
        if (unread) GuidePlaceholder(
            Modifier.fillMaxSize().layout { measurable, constraints ->
                // As wide as what the slide passes, not only what it ends on.
                val first = minOf(-strip.fromPx, 0f).roundToInt()
                val last = constraints.maxWidth + maxOf(-strip.fromPx, 0f).roundToInt()
                val from = ((row.endMs - strip.laidOutMs) * pxPerMs).roundToInt().coerceIn(first, last)
                val to = ((row.startMs - strip.laidOutMs) * pxPerMs).roundToInt().coerceIn(first, last)
                val (left, right) = if (from < last) from to last else first to to
                val span = measurable.measure(Constraints.fixed((right - left).coerceAtLeast(0), constraints.maxHeight))
                layout(constraints.maxWidth, constraints.maxHeight) { span.placeRelative(left, 0) }
            }.padding(horizontal = CellGapX),
            if (unreadFocus) .2f else .06f,
        )
        visible.forEach { index ->
            val block = blocks.getOrNull(index) ?: return@forEach
            key(block.key) {
                GuideBlockCell(
                    channel = row.channel,
                    measurer = measurer,
                    block = block,
                    focused = focusedMs != null && focusedMs in block.startMs until block.endMs,
                    pxPerMs = pxPerMs,
                    strip = strip,
                    drawnPx = drawnPx,
                    nowMs = nowMs,
                    format = format,
                    colorBy = color,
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
    measurer: TextMeasurer,
    block: GuideBlock,
    focused: Boolean,
    pxPerMs: Float,
    strip: StripPlace,
    drawnPx: Float,
    nowMs: Long,
    format: LiveTvFormat,
    colorBy: GuideColor,
    onSelect: () -> Unit,
    onDetails: () -> Unit,
) {
    val density = LocalDensity.current
    val widthPx = (block.endMs - block.startMs) * pxPerMs
    val width = with(density) { widthPx.toDp() }
    val onNow = nowMs in block.startMs until block.endMs
    fun cutPx() = strip.cutPx(block.startMs, guideNowViewStart(nowMs), pxPerMs)
    val program = block.single?.program
    val kind = program?.programKind
    val description = format.cellDescription(channel, block, nowMs, kind?.let { stringResource(it.label) })
    val details = stringResource(CommonR.string.tv_menu_details)
    val title = remember(block, format) { format.blockTitle(block) }
    val line = remember(block, format) { program?.let(format::episodeLine) }
    val mark = program?.mark(onNow)
    val markName = mark?.let { markName(it) }
    // Measured once, for those in view.
    val measured = remember(measurer, title, line, markName, density) { lazy(LazyThreadSafetyMode.NONE) { measurer.cellText(title, line, markName, density) } }
    val fit by remember(block, pxPerMs, drawnPx, strip, measured) {
        derivedStateOf {
            val left = (block.startMs - strip.laidOutMs) * pxPerMs
            val inView = minOf(left + widthPx, drawnPx) - maxOf(left, 0f)
            val room = minOf(left + widthPx - maxOf(left, 0f), drawnPx) - with(density) { ((LabelInset + CellGapX) * 2).toPx() }
            when {
                inView < with(density) { LabelMinWidth.toPx() } -> CellFit.Whole
                markName == null && title.surelyFits(room, density) -> CellFit.Whole
                else -> measured.value.fitting(room)
            }
        }
    }
    val accent = remember(program, colorBy, channel.color, block) {
        when (colorBy) {
            GuideColor.Type -> kind?.color
            GuideColor.Channel -> if (block.empty) null else TvChannelColor.of(channel.color)
            GuideColor.None -> null
        }?.let(LiveTvChannelColors::accent)
    }
    val fill = when {
        block.empty -> Color.White.copy(alpha = .04f)
        accent != null -> accent.copy(alpha = if (onNow) .4f else .17f)
        else -> Color.White.copy(alpha = if (onNow) .2f else .1f)
    }
    val color = when {
        focused -> Color.Black
        block.single?.noListing == true -> Color.White.copy(alpha = .6f)
        else -> Color.White
    }
    Box(
        modifier = Modifier
            .zIndex(if (focused) 1f else 0f)
            .offset { IntOffset(((block.startMs - strip.laidOutMs) * pxPerMs).roundToInt(), 0) }
            // A program can be wider than the screen: its width is
            // its length, not what the row has room for.
            .wrapContentWidth(Alignment.Start, unbounded = true)
            // The shortest program can have focus too, and shows it.
            .width(maxOf(width, CellGapX * 2 + 1.dp))
            .fillMaxHeight()
            .padding(CellGapX, CellGapY)
            // Plain shapes: a border, a clip or a layer for each cell would be felt in every step.
            .drawBehind {
                val cut = cutPx()
                if (cut >= size.width) return@drawBehind
                drawCell(if (focused) Color.White else fill, focused, cut)
                val bar = Size(2.dp.toPx(), 22.dp.toPx())
                val inset = 2.5.dp.toPx()
                if (accent != null && !focused && size.width - cut >= inset + bar.width) {
                    val x = if (layoutDirection == LayoutDirection.Rtl) size.width - cut - inset - bar.width else cut + inset
                    drawRoundRect(
                        accent.copy(alpha = if (onNow) .95f else .6f), Offset(x, (size.height - bar.height) / 2), bar, CornerRadius(bar.width / 2),
                    )
                }
            }
            // A title that is pinned to the edge does not go on over the next program while its own slides away.
            .drawWithContent { if (strip.fromPx == 0f) drawContent() else clipRect { this@drawWithContent.drawContent() } }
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
                    val view = drawnPx.roundToInt()
                    val start = ((block.startMs - strip.laidOutMs) * pxPerMs).roundToInt() + CellGapX.roundToPx()
                    val edge = if (cutPx() > 0f) CellGapX.roundToPx() else 0
                    val inset = (edge - start).coerceIn(0, constraints.maxWidth)
                    val end = (view - start).coerceIn(inset, constraints.maxWidth)
                    val readable = end - inset >= LabelMinWidth.roundToPx()
                    // The slide begins with the program here. A title that could be read there fades on the way out.
                    val drawnStart = start + strip.fromPx
                    val wasInView = minOf(drawnStart + constraints.maxWidth, drawnPx) - maxOf(drawnStart, 0f)
                    val leaves = !readable && wasInView >= LabelMinWidth.toPx()
                    // A title runs on past the end of the screen like its cell, and is not broken there.
                    val room = minOf(if (readable) constraints.maxWidth - inset else constraints.maxWidth, view)
                    val label = if (readable || leaves) measurable.measure(constraints.copy(minWidth = 0, maxWidth = room)) else null
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        if (readable && start >= edge && drawnStart >= edge) label?.placeRelative(0, 0)
                        // The title stays at the edge of the screen while its program slides past it.
                        else label?.placeRelativeWithLayer(0, 0) {
                            val slidePx = strip.slidePx
                            val atEdge = (edge - start - slidePx).coerceIn(0f, constraints.maxWidth.toFloat())
                            translationX = if (layoutDirection == LayoutDirection.Rtl) -atEdge else atEdge
                            if (leaves) alpha = (abs(slidePx) / LabelMinWidth.toPx()).coerceAtMost(1f)
                        }
                    }
                }
                .fillMaxHeight(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.padding(horizontal = LabelInset), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Marked(mark.takeIf { fit.mark == MarkPlace.Title }, color) { modifier ->
                    Text(
                        title,
                        modifier = modifier,
                        style = CellTitle.shrunk(fit.scale).fromLayoutStart(),
                        color = color,
                        maxLines = if (line == null) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (line != null) Marked(mark.takeIf { fit.mark == MarkPlace.Line }, color) { modifier ->
                    Text(line, modifier, color.copy(alpha = .75f), style = CellLine.fromLayoutStart(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** The guide's text. Inter is a little wider than the font of Apple TV, and is set closer to match. */
internal val GuideText = TextStyle(fontFamily = InterFamily, letterSpacing = (-.02).em, textDirection = TextDirection.Content)
private val CellTitle = GuideText.copy(fontSize = appleTvText(26), lineHeight = appleTvText(31), fontWeight = FontWeight.SemiBold)
private val CellLine = GuideText.copy(fontSize = appleTvText(23), lineHeight = appleTvText(27))
private val MarkText = GuideText.copy(fontSize = appleTvText(18), fontWeight = FontWeight.Bold)
private val TickLine = Color.White.copy(alpha = .16f)

/** The red of Apple TV's guide. */
internal val GuideRed = Color(0xFFFF4245)

private enum class MarkPlace { Title, Line }

/** How a cell's title and mark go in the room it has. */
private data class CellFit(val mark: MarkPlace?, val scale: Float) {
    companion object {
        val Whole = CellFit(null, 1f)
    }
}

/**
 * How wide a cell's texts are: the title on one line, and on the two it breaks into best; its episode, as far as the
 * mark leaves it; and the mark with the space before it.
 */
private class CellText(val title: Float, val broken: Float, val line: Float?, val badge: Float?) {
    /**
     * As on Apple TV. A title without an episode takes two lines, and above one a single line. It shrinks a little before
     * it is cut. The mark comes after the title when both fit, else after the episode, and else it is left out.
     */
    fun fitting(room: Float): CellFit {
        val mark = when {
            badge == null -> null
            (if (line == null) broken * TITLE_SHRINKS_TO else title) + badge <= room -> MarkPlace.Title
            line != null && line + badge <= room -> MarkPlace.Line
            else -> null
        }
        val left = if (mark == MarkPlace.Title) room - (badge ?: 0f) else room
        return CellFit(mark, scaleTo(left, if (line != null || title <= left) title else broken, TITLE_SHRINKS_TO))
    }
}

/** How far a title shrinks before it is cut short. */
private const val TITLE_SHRINKS_TO = .85f

/** What [width] is drawn at in [room], in steps, so that not every title has a text size of its own. */
private fun scaleTo(room: Float, width: Float, least: Float): Float =
    if (width <= room) 1f else (floor(room / width * 50) / 50).coerceIn(least, 1f)

private fun TextStyle.shrunk(scale: Float): TextStyle = if (scale == 1f) this else copy(fontSize = fontSize * scale, lineHeight = lineHeight * scale)

/** Whether a title fits on one line even if its letters are as wide as they come. Most do, and need no measuring. */
private fun String.surelyFits(room: Float, density: Density): Boolean {
    val most = sumOf { letter ->
        when (letter) {
            ' ' -> .3
            'm', 'w' -> 1.0
            in 'a'..'z' -> .68
            in '!'..'\u024F' -> 1.1
            // Inter does not draw most others, and how wide they are depends on the device.
            else -> 2.0
        }
    }
    return most * with(density) { CellTitle.fontSize.toPx() } <= room
}

private fun TextMeasurer.oneLine(text: String, style: TextStyle, density: Density) =
    measure(text, style, maxLines = 1, softWrap = false, density = density)

private fun TextMeasurer.scaleFor(text: String, room: Float, least: Float, density: Density): Float =
    if (text.surelyFits(room, density)) 1f
    else scaleTo(room, oneLine(text, CellTitle, density).size.width.toFloat(), least)

private fun TextMeasurer.cellText(title: String, line: String?, mark: String?, density: Density): CellText {
    val whole = oneLine(title, CellTitle, density)
    val width = whole.size.width.toFloat()
    // Where a line can end in the one line says how long both lines are when it breaks there. Above an episode it can't.
    val broken = if (line != null) null else with(BreakIterator.getLineInstance()) {
        setText(title)
        val start = whole.getHorizontalPosition(0, usePrimaryDirection = true)
        fun before(offset: Int) = abs(whole.getHorizontalPosition(offset, usePrimaryDirection = true) - start)
        generateSequence { next() }.takeWhile { it != BreakIterator.DONE && it < title.length }
            // The space a line ends with takes no room.
            .minOfOrNull { at -> maxOf(before(title.substring(0, at).trimEnd().length), width - before(at)) }
    }
    return CellText(
        width, broken ?: width,
        if (line == null || mark == null) line?.let { 0f }
        else minOf(oneLine(line, CellLine, density).size.width.toFloat(), with(density) { 60.dp.toPx() }),
        mark?.let { oneLine(it, MarkText, density).size.width + with(density) { 12.dp.toPx() } },
    )
}

@Composable
private fun markName(mark: ProgramMark): String = stringResource(mark.text).displayUppercase()

/** [text] with a program's mark after it, in the text's own [color] but for a live broadcast. */
@Composable
internal fun Marked(mark: ProgramMark?, color: Color, text: @Composable RowScope.(Modifier) -> Unit) {
    if (mark == null) return Row { text(Modifier) }
    val name = stringResource(mark.text)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        text(Modifier.weight(1f, fill = false).alignByBaseline())
        val live = mark == ProgramMark.Live
        Text(
            markName(mark), color = if (live) Color.White else color, style = MarkText, maxLines = 1,
            modifier = Modifier.alignByBaseline().clearAndSetSemantics { this.text = AnnotatedString(name) }
                .drawBehind {
                    val corner = CornerRadius(4.dp.toPx())
                    if (live) return@drawBehind drawRoundRect(GuideRed, cornerRadius = corner)
                    val stroke = .5.dp.toPx()
                    drawRoundRect(
                        color.copy(alpha = color.alpha / 2), Offset(stroke / 2, stroke / 2), Size(size.width - stroke, size.height - stroke),
                        corner, Stroke(stroke),
                    )
                }
                .padding(horizontal = 4.dp, vertical = .5.dp),
        )
    }
}

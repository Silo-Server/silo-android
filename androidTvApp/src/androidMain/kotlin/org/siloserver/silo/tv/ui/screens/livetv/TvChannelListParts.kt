package org.siloserver.silo.tv.ui.screens.livetv

import androidx.annotation.StringRes
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import java.text.Normalizer
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.livetv.LivePlaceholder
import org.siloserver.silo.common.livetv.LiveSearch
import org.siloserver.silo.common.livetv.LiveTvChannelColors
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveTvList
import org.siloserver.silo.common.livetv.LiveTvListMetrics
import org.siloserver.silo.common.livetv.rowsOnScreen
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.OnNowProgram
import org.siloserver.silo.livetv.TvChannelColor
import org.siloserver.silo.livetv.TvLineup
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.model.livetv.TvProgramKind
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.LiveRed
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.tv.ui.screens.player.TvPlayerTypeStyles
import org.siloserver.silo.viewmodel.GuideFilter

private val RowShape = RoundedCornerShape(9.dp)
internal val TvListRowHeight = 57.dp
internal val TvListRowGap = 3.dp

// tvOS's own sizes, as [TvPlayerType] converts them.
private val TvPlayerTypeStyles.ListTitle get() = HeaderTitle.copy(fontSize = 19.8.sp, lineHeight = 24.sp, color = Color.White)
private val TvPlayerTypeStyles.ListLabel get() = ControlLabel.copy(fontSize = 16.3.sp, lineHeight = 20.5.sp)
private val TvPlayerTypeStyles.ListSection get() = ControlLabel.copy(fontSize = 13.4.sp, lineHeight = 17.sp)
private val TvPlayerTypeStyles.ListSmall get() = Figures.copy(fontSize = 12.8.sp, lineHeight = 16.sp, fontWeight = FontWeight.Normal)
private val TvPlayerTypeStyles.ListText get() = ControlLabel.copy(color = Color.White)

private fun white(alpha: Float) = Color.White.copy(alpha = alpha)

/** A row, white with focus. The highlight snaps: a fade would draw the text anew in every frame of it. */
@Composable
private fun ListRow(
    modifier: Modifier,
    current: Boolean,
    onClick: () -> Unit,
    padding: PaddingValues = PaddingValues(horizontal = 10.dp),
    spacing: Dp = 7.dp,
    resting: Color = if (current) white(0.12f) else Color.Transparent,
    /** Half as strong until it has focus. */
    dim: Boolean = false,
    content: @Composable RowScope.(ink: Color, focused: Boolean) -> Unit,
) {
    // Not from the interactions: a row that takes the place of a focused one has focus before they are read.
    var focused by remember { mutableStateOf(false) }
    val presses = remember { MutableInteractionSource() }
    val pressed by presses.collectIsPressedAsState()
    Row(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .graphicsLayer {
                val scale = if (pressed) 0.98f else 1f
                scaleX = scale
                scaleY = scale
                alpha = if (dim && !focused) 0.5f else 1f
            }
            .fillMaxWidth()
            .background(if (focused) Color.White else resting, RowShape)
            .clickable(interactionSource = presses, indication = null, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { selected = current }
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) { content(if (focused) Color.Black else Color.White, focused) }
}

/** An arrow that takes no more room than it draws: the icon's own margins would move what stands beside it. */
@Composable
private fun Arrow(icon: ImageVector, width: Dp, size: Dp, tint: Color) = Box(Modifier.width(width), contentAlignment = Alignment.Center) {
    Icon(icon, null, tint = tint, modifier = Modifier.requiredSize(size))
}

/** What the list calls what is on. */
@Composable
private fun titleOf(entry: OnNowEntry): String =
    entry.now?.heading ?: stringResource(if (entry.noListing) R.string.tv_guide_noListings else R.string.tv_guide_nothingScheduled)

/** "50m" or "1h 0m". */
@Composable
private fun duration(minutes: Int): String =
    if (minutes < 60) stringResource(R.string.catalog_runtimeMinutesShort, LocaleFormat.integer(minutes))
    else stringResource(R.string.catalog_runtimeHoursMinutes, LocaleFormat.integer(minutes / 60), LocaleFormat.integer(minutes % 60))

@Composable
private fun timeLeft(endMs: Long, nowMs: Long): String =
    stringResource(R.string.tv_progress_timeLeft, duration(((endMs - nowMs + 59_999) / 60_000).toInt().coerceAtLeast(1)))

/** A channel, what is on, and on the selected one what the arrow opens. */
@Composable
internal fun TvListChannelRow(
    /** Null while the row is being read. */
    entry: OnNowEntry?,
    watching: Boolean,
    nowMs: Long,
    format: LiveTvFormat,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val loading = stringResource(R.string.tv_onNow_loading)
    ListRow(
        // No button to TalkBack before there is a channel to watch.
        modifier.then(if (entry == null) Modifier.clearAndSetSemantics { contentDescription = loading } else Modifier).height(TvListRowHeight),
        watching, onClick, PaddingValues(start = 7.dp, end = 4.dp), spacing = 9.dp, dim = entry?.channel?.cannotPlay == true,
    ) { ink, focused ->
        // Only seen where the list changed under the remote: rows that are not read yet take no focus.
        if (entry != null) ChannelRowContent(entry, watching, nowMs, format, ink, focused)
        else if (focused) LivePlaceholder(Modifier.size(170.dp, 14.dp))
    }
}

@Composable
private fun RowScope.ChannelRowContent(
    entry: OnNowEntry,
    watching: Boolean,
    nowMs: Long,
    format: LiveTvFormat,
    ink: Color,
    focused: Boolean,
) {
    val channel = entry.channel
    // Found by what comes on later: that is what the viewer looked for, and what is on now says nothing about it.
    val later = format.upcomingMatch(channel, nowMs)
    val status = when {
        channel.cannotPlay -> stringResource(R.string.tv_live_unplayable)
        watching -> stringResource(R.string.tv_player_watching)
        later == null -> entry.now?.let { timeLeft(it.endMs, nowMs) }
        else -> null
    }
    val opens = focused && entry.next != null
    val spoken = format.cardDescription(entry)
    val small = TvPlayerType.ListSmall.copy(color = ink.copy(alpha = 0.78f))
    LiveTvChannelTile(channel, 31.dp)
    Column(Modifier.weight(1f).clearAndSetSemantics { contentDescription = spoken }) {
        Row(
            Modifier.heightIn(min = 14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.5.dp),
            ) {
                channel.number?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = small.copy(fontWeight = FontWeight.Bold), maxLines = 1)
                }
                Text(
                    channel.name, style = small, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (channel.favorite) Icon(Icons.Rounded.Star, null, tint = ink.copy(alpha = 0.78f), modifier = Modifier.size(11.dp))
            }
            // Never more than half of the line.
            if (status != null) Text(
                status, style = small, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 120.dp),
            )
        }
        Row(
            Modifier.padding(top = 2.5.dp).heightIn(min = 18.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Text(
                later ?: titleOf(entry), style = TvPlayerType.ListLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (opens) Text(
                stringResource(R.string.home_addRow_sectionSchedule),
                style = TvPlayerType.RowDetail.copy(color = ink.copy(alpha = 0.66f), fontWeight = FontWeight.SemiBold), maxLines = 1,
            )
        }
        ProgressLine(entry.now?.takeIf { later == null }?.progress(nowMs), onWhite = focused)
    }
    // Its room is kept on every row, so the bars keep their length.
    Box(Modifier.width(14.dp)) {
        if (opens) Arrow(Icons.AutoMirrored.Rounded.KeyboardArrowRight, 14.dp, 21.dp, ink)
    }
}

@Composable
private fun ProgressLine(progress: Float?, onWhite: Boolean) = Box(
    Modifier.padding(top = 3.dp).fillMaxWidth().height(2.5.dp).background(
        if (progress == null) Color.Transparent else if (onWhite) Color.Black.copy(alpha = 0.2f) else white(0.22f), CircleShape,
    ),
) {
    if (progress != null) Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(LiveRed, CircleShape))
}

/** [kind] stands close under the title. */
@Composable
internal fun TvListHeading(title: String, count: Int?, kind: TvProgramKind? = null) = Column {
    Row(
        Modifier.fillMaxWidth().heightIn(min = if (kind == null) 54.dp else 47.dp)
            .padding(start = 17.dp, end = 17.dp, top = 22.dp, bottom = if (kind == null) 7.dp else 0.dp)
            .wrapContentHeight(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            title, style = TvPlayerType.ListTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).alignByBaseline().semantics { heading() },
        )
        if (count != null) Text(
            LocaleFormat.groupedCount(count), style = TvPlayerType.Figures.copy(color = white(0.68f)), maxLines = 1,
            modifier = Modifier.alignByBaseline(),
        )
    }
    if (kind != null) TvListKindLine(kind)
}

/** The type in use, whatever else the list is narrowed to. */
@Composable
internal fun TvListKindLine(kind: TvProgramKind) = Row(
    Modifier.fillMaxWidth().padding(start = 17.dp, end = 17.dp, bottom = 7.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
) {
    Icon(Icons.Rounded.FilterList, null, tint = white(0.74f), modifier = Modifier.size(15.dp))
    Text(stringResource(kind.label), style = TvPlayerType.RowDetail.copy(color = white(0.74f)), maxLines = 1)
}

@get:StringRes
internal val TvProgramKind.label: Int
    get() = when (this) {
        TvProgramKind.Movie -> R.string.web_tv_kind_movie
        TvProgramKind.Series -> R.string.web_tv_kind_series
        TvProgramKind.Sports -> R.string.web_tv_kind_sports
        TvProgramKind.News -> R.string.web_tv_kind_news
        TvProgramKind.Kids -> R.string.web_tv_kind_kids
        TvProgramKind.Music -> R.string.web_tv_kind_music
        TvProgramKind.Documentary -> R.string.web_tv_kind_documentary
        TvProgramKind.Shopping -> R.string.web_tv_kind_shopping
    }

/** The web guide's colors. Color is never the only sign: the name stands beside it. */
internal val TvProgramKind.color: TvChannelColor
    get() = when (this) {
        TvProgramKind.Movie -> TvChannelColor.Purple
        TvProgramKind.Series -> TvChannelColor.Blue
        TvProgramKind.Sports -> TvChannelColor.Green
        TvProgramKind.News -> TvChannelColor.Amber
        TvProgramKind.Kids -> TvChannelColor.Pink
        TvProgramKind.Music -> TvChannelColor.Red
        TvProgramKind.Documentary -> TvChannelColor.Teal
        TvProgramKind.Shopping -> TvChannelColor.Slate
    }

/** What type of program is on, in the player's title. */
@Composable
internal fun TvKindLabel(kind: TvProgramKind, style: TextStyle) = Row(
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.4.dp),
) {
    Box(Modifier.size(9.dp).background(LiveTvChannelColors.accent(kind.color), RoundedCornerShape(2.7.dp)))
    Text(stringResource(kind.label), style = style, maxLines = 1)
}

@Composable
internal fun scopeName(filter: GuideFilter, recent: Boolean, collections: List<TvCollection>): String = when {
    recent -> stringResource(R.string.setup_recent)
    filter == GuideFilter.Favorites -> stringResource(R.string.tv_guide_favorites)
    filter is GuideFilter.Collection -> collections.firstOrNull { it.id == filter.id }?.name.orEmpty()
    filter is GuideFilter.Group -> filter.name
    else -> stringResource(R.string.tv_player_allChannels)
}

@Composable
internal fun TvListField(
    text: String,
    onChange: (String) -> Unit,
    label: String,
    /** Counts the times the viewer chose the search. */
    asked: Int,
    onFocus: (Boolean) -> Unit,
    onDown: () -> Unit,
    top: Dp = 15.dp,
) = Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = top, bottom = 7.dp).onFocusChanged { onFocus(it.hasFocus) }) {
    LiveSearch(text, onChange, tv = true, onCancel = null, takeFocus = false, onDown = onDown, label = label, asked = asked)
}

@Composable
private fun Spinner(modifier: Modifier = Modifier) =
    CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = modifier.size(28.dp))

/** Before the first answer. Something has to hold focus for the menu and Back, here and in the two below. */
@Composable
internal fun TvListLoading(focus: Modifier) {
    val label = stringResource(R.string.tv_onNow_loading)
    Box(focus.focusable().fillMaxSize().semantics { contentDescription = label }, contentAlignment = Alignment.Center) { Spinner() }
}

@Composable
internal fun TvListRetry(focus: Modifier, onClick: () -> Unit) = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
    ListButton(stringResource(R.string.common_retry), focus, onClick)
}

@Composable
internal fun TvListEmpty(text: String, action: String, focus: Modifier, onClick: () -> Unit) = Column(
    Modifier.fillMaxSize().padding(start = 17.dp, end = 17.dp, top = 30.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(text, style = TvPlayerType.HeaderLine.copy(color = white(0.8f), fontWeight = FontWeight.Normal, textAlign = TextAlign.Center))
    ListButton(action, focus, onClick)
}

@Composable
private fun ListButton(label: String, focus: Modifier, onClick: () -> Unit) = ListRow(
    focus.width(IntrinsicSize.Max).height(33.dp), false, onClick, PaddingValues(horizontal = 20.dp), resting = white(0.12f),
) { ink, _ -> Text(label, style = TvPlayerType.ListLabel.copy(color = ink), maxLines = 1) }

/** Over the end of the rows that are read, while the next ones are on their way. */
@Composable
internal fun BoxScope.TvListMore(list: LazyListState, isRead: (Int) -> Boolean) {
    val latest by rememberUpdatedState(isRead)
    val waits by remember(list) { derivedStateOf { list.rowsOnScreen?.let { !latest(it.first) || !latest(it.last) } == true } }
    if (waits) Spinner(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp))
}

/** The types of program. Each narrows whatever else is listed. */
@Composable
internal fun TvListKinds(inUse: TvProgramKind?, first: Modifier, onChoose: (TvProgramKind?) -> Unit) = Column(Modifier.fillMaxSize()) {
    TvListHeading(stringResource(R.string.web_tv_typeFilter_label), null)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        (listOf(null) + TvProgramKind.entries).forEach { kind ->
            ListRow((if (kind == inUse) first else Modifier).height(40.dp), kind == inUse, { onChoose(kind) }) { ink, _ ->
                Text(
                    stringResource(kind?.label ?: R.string.web_tv_typeFilter_all), style = TvPlayerType.ListLabel.copy(color = ink),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (kind == inUse) Icon(Icons.Rounded.Check, null, tint = ink, modifier = Modifier.size(18.dp))
            }
        }
    }
}

internal data class TvListName(val filter: GuideFilter, val name: String, val count: Int)

private val Accents = Regex("[\\u0300-\\u036f]+")

/** As a search compares names: "cafe" finds "Café". */
internal fun folded(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD).replace(Accents, "").lowercase()

/** Every group or collection, by name, with a search over them. */
@Composable
internal fun TvListNames(
    title: String,
    searchLabel: String,
    names: List<TvListName>,
    inUse: GuideFilter,
    query: String,
    onQuery: (String) -> Unit,
    onField: (Boolean) -> Unit,
    first: Modifier,
    /** The scroll offset that puts a row in the middle. */
    centered: (row: Dp) -> Int,
    onDown: () -> Unit,
    onChoose: (GuideFilter) -> Unit,
) = Column(Modifier.fillMaxSize()) {
    // There can be thousands of them, and each letter goes through all.
    val compared = remember(names) { names.map { folded(it.name) } }
    val shown = remember(names, query) {
        val words = folded(query).split(Whitespace).filter(String::isNotEmpty)
        if (words.isEmpty()) names else names.filterIndexed { index, _ -> words.all { it in compared[index] } }
    }
    // Opens on the one in use. A search starts at its first match.
    val start = remember(shown) { if (query.isBlank()) shown.indexOfFirst { it.filter == inUse }.coerceAtLeast(0) else 0 }
    val list = remember(shown) { LazyListState().apply { requestScrollToItem(start, centered(NameHeight)) } }
    // Where focus enters. The one in use can be far from the rows on screen by the time the viewer leaves the field.
    var entered by remember(shown) { mutableIntStateOf(start) }
    TvListHeading(title, names.size)
    TvListField(query, onQuery, searchLabel, asked = 0, onField, onDown = {
        entered = list.firstVisibleItemIndex
        onDown()
    }, top = 3.dp)
    if (shown.isEmpty()) return@Column TvListEmpty(stringResource(R.string.search_empty), stringResource(R.string.filters_clear), first) { onQuery("") }
    LazyColumn(
        state = list,
        contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(2.5.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        itemsIndexed(shown, key = { _, it -> it.filter.toString() }) { index, entry ->
            ListRow((if (index == entered) first else Modifier).height(NameHeight), entry.filter == inUse, { onChoose(entry.filter) }) { ink, _ ->
                Text(
                    entry.name, style = TvPlayerType.ListLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(LocaleFormat.integer(entry.count), style = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.7f)), maxLines = 1)
            }
        }
    }
}

private val NameHeight = 40.dp
private val Whitespace = Regex("\\s+")

/** What one channel shows now and next. A later program can be watched once it has started. */
@Composable
internal fun TvListSchedule(
    channel: OnNowEntry,
    rest: TvListRest,
    host: LiveTvList,
    serverNow: () -> Long,
    first: Modifier,
    onWatch: () -> Unit,
) = Column(Modifier.fillMaxSize()) {
    val format = host.format
    Row(
        Modifier.fillMaxWidth().padding(start = 17.dp, end = 17.dp, top = 19.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Arrow(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, 8.dp, 25.dp, white(0.75f))
        LiveTvChannelTile(channel.channel, 26.dp)
        Text(
            channel.channel.name, style = TvPlayerType.ListTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
    }
    // It can stay open for long, so it goes by what was read last.
    val entry = rest.known(channel).at(host.now)
    val later = tvLaterPrograms(entry, rest.program, host.now)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        ProgramRow(
            stringResource(R.string.tv_guide_onNow), titleOf(entry), entry.now?.let { timeLeft(it.endMs, host.now) },
            first.onFocusChanged { if (it.isFocused) rest.program = null }, onWatch,
        )
        later.forEach { program ->
            key(program.program.id) {
                ProgramRow(
                    format.time(program.startMs), program.heading,
                    ((program.endMs - program.startMs) / 60_000).toInt().takeIf { it > 0 }?.let { duration(it) },
                    Modifier.onFocusChanged { if (it.isFocused) rest.program = program },
                ) { if (serverNow() in program.startMs until program.endMs) onWatch() }
            }
        }
    }
}

/** The programs still to come. One that starts leaves them, unless the viewer is on it: the remote would lose its place. */
internal fun tvLaterPrograms(entry: OnNowEntry, focused: OnNowProgram?, nowMs: Long): List<OnNowProgram> {
    val later = entry.following.filter { it.startMs > nowMs }
    return if (focused == null || later.any { it.program.id == focused.program.id }) later else listOf(focused) + later
}

@Composable
private fun ProgramRow(time: String, title: String, trailing: String?, modifier: Modifier, onClick: () -> Unit) =
    ListRow(modifier.height(46.dp), false, onClick) { ink, _ ->
        val faint = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.75f))
        Text(time, style = faint, maxLines = 1, modifier = Modifier.width(71.dp))
        Text(
            title, style = TvPlayerType.ListLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) Text(trailing, style = faint, maxLines = 1)
    }

/** Icons at the edge, one for each section. The arrow towards it widens it over the channels, with names. */
@Composable
internal fun TvListMenu(
    open: Boolean,
    current: TvListMenuEntry,
    kind: TvProgramKind?,
    hasRecent: Boolean,
    /** Scheduled channels alone have no types to choose from. */
    hasKinds: Boolean,
    collections: List<TvListMenuEntry>,
    groups: List<TvListMenuEntry>,
    lineup: TvLineup,
    offersHideTips: Boolean,
    onWiden: () -> Unit,
    onChoose: (TvListMenuEntry) -> Unit,
    modifier: Modifier,
) {
    val top = buildList {
        add(TvListMenuEntry.Search)
        if (hasRecent) add(TvListMenuEntry.Recent)
        add(TvListMenuEntry.Listed(GuideFilter.Favorites))
        add(TvListMenuEntry.Listed(GuideFilter.All))
        if (hasKinds) add(TvListMenuEntry.Kind)
    }
    val width = animateDpAsState(if (open) LiveTvListMetrics.WideRail else LiveTvListMetrics.Rail, tween(120, easing = EaseOut))
    Box(
        modifier.fillMaxHeight().clipToBounds().background(MenuFill)
            .drawWithContent {
                drawContent()
                val line = 0.5.dp.toPx()
                drawRect(
                    white(0.08f), Offset(if (layoutDirection == LayoutDirection.Ltr) size.width - line else 0f, 0f), Size(line, size.height),
                )
            }
            // The entries keep their full width, so only the edge moves and nothing is laid out anew.
            .layout { measurable, constraints ->
                val entries = measurable.measure(constraints.copy(minWidth = 0, maxWidth = LiveTvListMetrics.WideRail.roundToPx()))
                layout(width.value.roundToPx(), entries.height) { entries.placeRelative(0, 0) }
            },
    ) {
        if (open) WideMenu(top, current, kind, collections, groups, lineup, offersHideTips, onChoose)
        else Rail(top, current, kind, collections, groups, onWiden)
    }
}

@Composable
private fun Rail(
    top: List<TvListMenuEntry>,
    current: TvListMenuEntry,
    kind: TvProgramKind?,
    collections: List<TvListMenuEntry>,
    groups: List<TvListMenuEntry>,
    onWiden: () -> Unit,
) {
    val label = stringResource(R.string.tv_guide_filterLabel)
    val used = (current as? TvListMenuEntry.Listed)?.filter
    Column(
        Modifier.width(LiveTvListMetrics.Rail).fillMaxHeight().padding(top = 22.dp)
            // One button for TalkBack. The remote's arrow does the same.
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Button
                onClick { onWiden(); true }
            },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        top.forEach { RailIcon(it.icon, if (it == TvListMenuEntry.Kind) kind != null else it == current) }
        if (collections.isNotEmpty()) {
            Divider(15.dp)
            RailIcon(Icons.Outlined.Layers, used is GuideFilter.Collection)
        }
        if (groups.isNotEmpty()) {
            Divider(15.dp)
            RailIcon(Icons.Outlined.Folder, used is GuideFilter.Group)
        }
    }
}

@Composable
private fun WideMenu(
    top: List<TvListMenuEntry>,
    current: TvListMenuEntry,
    kind: TvProgramKind?,
    collections: List<TvListMenuEntry>,
    groups: List<TvListMenuEntry>,
    lineup: TvLineup,
    offersHideTips: Boolean,
    onChoose: (TvListMenuEntry) -> Unit,
) {
    val focus = remember { FocusRequester() }
    // Of the row in use itself: as the list gives focus up, it can land on the first entry by itself.
    var landed by remember { mutableStateOf(false) }
    val all = top + collections + groups
    val start = current.takeIf { it in all } ?: TvListMenuEntry.Listed(GuideFilter.All)
    LaunchedEffect(Unit) {
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts, awaitAttempt = { withFrameNanos { } },
            requestFocus = focus::requestFocus, isFocused = { landed },
        )
    }
    val row: @Composable (TvListMenuEntry) -> Unit = { entry ->
        val spot = if (entry == start) Modifier.focusRequester(focus).onFocusChanged { if (it.isFocused) landed = true } else Modifier
        MenuRow(entry, entry == current, kind, lineup, spot) { onChoose(entry) }
    }
    Column(
        Modifier.width(LiveTvListMetrics.WideRail).fillMaxHeight()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        top.forEach { row(it) }
        Section(stringResource(R.string.tv_collections_title), collections, row)
        Section(stringResource(R.string.tv_player_groups), groups, row)
        if (offersHideTips) {
            Divider(15.dp)
            row(TvListMenuEntry.HideTips)
        }
    }
}

@Composable
private fun Section(title: String, entries: List<TvListMenuEntry>, row: @Composable (TvListMenuEntry) -> Unit) {
    if (entries.isEmpty()) return
    Divider(3.dp, top = 7.dp, bottom = 0.dp)
    Text(
        title, style = TvPlayerType.ListSection.copy(color = white(0.66f)), maxLines = 1,
        modifier = Modifier.padding(start = 11.dp, end = 11.dp, top = 7.dp).semantics { heading() },
    )
    entries.forEach { row(it) }
}

@Composable
private fun Divider(inset: Dp, top: Dp = 4.dp, bottom: Dp = 4.dp) =
    Box(Modifier.padding(start = inset, end = inset, top = top, bottom = bottom).fillMaxWidth().height(0.5.dp).background(white(0.18f)))

@Composable
private fun RailIcon(icon: ImageVector, on: Boolean) = Box(
    Modifier.size(40.dp, 34.dp).background(if (on) white(0.14f) else Color.Transparent, RowShape), contentAlignment = Alignment.Center,
) { Icon(icon, null, tint = white(if (on) 1f else 0.7f), modifier = Modifier.size(19.dp)) }

@Composable
private fun MenuRow(
    entry: TvListMenuEntry,
    current: Boolean,
    kind: TvProgramKind?,
    lineup: TvLineup,
    modifier: Modifier,
    onClick: () -> Unit,
) = ListRow(modifier.height(33.dp), current, onClick, PaddingValues(horizontal = 11.dp), spacing = 11.dp) { ink, _ ->
    // The names of a section stand without the section's icon.
    val listed = (entry as? TvListMenuEntry.Listed)?.filter
    if (listed !is GuideFilter.Collection && listed !is GuideFilter.Group &&
        entry != TvListMenuEntry.EveryCollection && entry != TvListMenuEntry.EveryGroup
    ) Icon(entry.icon, null, tint = ink, modifier = Modifier.size(18.dp))
    Text(
        when (entry) {
            TvListMenuEntry.Search -> stringResource(R.string.nav_search)
            TvListMenuEntry.Recent -> stringResource(R.string.setup_recent)
            is TvListMenuEntry.Listed -> scopeName(entry.filter, false, lineup.collections)
            TvListMenuEntry.Kind -> stringResource(R.string.web_tv_typeFilter_label)
            TvListMenuEntry.EveryCollection -> stringResource(R.string.tv_player_allCollections)
            TvListMenuEntry.EveryGroup -> stringResource(R.string.tv_player_allGroups)
            TvListMenuEntry.HideTips -> stringResource(R.string.tv_player_hideTips)
        },
        style = TvPlayerType.ListLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
    )
    val more = when (entry) {
        TvListMenuEntry.Kind -> kind?.let { stringResource(it.label) }.orEmpty()
        TvListMenuEntry.EveryCollection -> LocaleFormat.groupedCount(lineup.collections.size)
        TvListMenuEntry.EveryGroup -> LocaleFormat.groupedCount(lineup.groups.size)
        else -> null
    }
    if (more != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        val faint = ink.copy(alpha = 0.7f)
        // The entry's own name matters more.
        if (more.isNotEmpty()) Text(
            more, style = TvPlayerType.Figures.copy(fontSize = 13.4.sp, fontWeight = FontWeight.Normal, color = faint),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 44.dp),
        )
        Arrow(Icons.AutoMirrored.Rounded.KeyboardArrowRight, 7.dp, 19.dp, faint)
    }
}

private val TvListMenuEntry.icon: ImageVector
    get() = when (this) {
        TvListMenuEntry.Search -> Icons.Rounded.Search
        TvListMenuEntry.Recent -> Icons.Rounded.Schedule
        is TvListMenuEntry.Listed -> if (filter == GuideFilter.Favorites) Icons.Rounded.StarBorder else Icons.AutoMirrored.Rounded.List
        TvListMenuEntry.Kind -> Icons.Rounded.FilterList
        TvListMenuEntry.EveryCollection -> Icons.Outlined.Layers
        TvListMenuEntry.EveryGroup -> Icons.Outlined.Folder
        TvListMenuEntry.HideTips -> Icons.Rounded.Close
    }

private val MenuFill = Color(0xFF1D1F25)

/** Beside the list: the tip over the picture, and under it what the selected channel or program is about. */
@Composable
internal fun BoxScope.TvListDetails(host: LiveTvList, rest: TvListRest, showsTip: Boolean) = Column(
    Modifier.align(AbsoluteAlignment.TopRight).fillMaxSize().absolutePadding(left = LiveTvListMetrics.Width),
) {
    Box(Modifier.fillMaxWidth().height(LiveTvListMetrics.PictureTop).padding(start = 15.dp), contentAlignment = Alignment.CenterStart) {
        if (showsTip) Text(stringResource(R.string.tv_player_holdTip), style = TvPlayerType.RowDetail.copy(color = white(0.6f)), maxLines = 1)
    }
    Spacer(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
    val entry = rest.shown?.at(host.now) ?: return@Column
    // One that has started meanwhile is what is on.
    val later = rest.program?.takeIf { it.program.id != entry.now?.program?.id }
    val shown = later ?: entry.now
    val format = host.format
    val faint = TvPlayerType.RowDetail.copy(color = white(0.72f))
    Column(
        Modifier.fillMaxSize().padding(start = 15.dp, end = 30.dp, top = 13.dp).semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        Text(
            later?.heading ?: titleOf(entry), style = TvPlayerType.ListText.copy(fontSize = 18.6.sp, lineHeight = 22.5.sp),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            listOfNotNull(entry.channel.name, shown?.let { format.zonedTimeRange(it.startMs, it.endMs) }).joinToString(" · "),
            style = faint, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        val about = rest.about(shown) ?: entry.now?.summary?.overview?.takeIf { later == null && it.isNotBlank() }
        if (about != null) Text(
            about, style = TvPlayerType.ListText.copy(fontWeight = FontWeight.Normal, lineHeight = 19.8.sp, color = white(0.86f)),
            maxLines = if (later == null) 2 else 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.5.dp),
        )
        val next = if (later != null) emptyList() else entry.following.filter { it.startMs > host.now }.take(2)
        if (next.isNotEmpty()) {
            Text(
                stringResource(R.string.home_addRow_sectionSchedule),
                style = faint.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.padding(top = 5.5.dp),
            )
            // Two columns, so the titles stand under each other.
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(2.5.dp)) {
                    next.forEach {
                        Text(
                            format.time(it.startMs), maxLines = 1,
                            style = TvPlayerType.ListText.copy(fontWeight = FontWeight.Normal, fontFeatureSettings = "tnum", color = white(0.72f)),
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.5.dp)) {
                    next.forEach { Text(it.heading, style = TvPlayerType.ListText, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

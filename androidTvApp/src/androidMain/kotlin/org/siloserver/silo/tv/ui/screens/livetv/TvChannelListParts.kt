package org.siloserver.silo.tv.ui.screens.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.livetv.LivePlaceholder
import org.siloserver.silo.common.livetv.LiveSearch
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.common.livetv.LiveTvList
import org.siloserver.silo.common.livetv.LiveTvListMetrics
import org.siloserver.silo.livetv.GuideCell
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.livetv.TvLineup
import org.siloserver.silo.model.livetv.TvCollection
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.player.LiveRed
import org.siloserver.silo.tv.ui.screens.player.TvPlayerChrome
import org.siloserver.silo.tv.ui.screens.player.TvPlayerType
import org.siloserver.silo.viewmodel.GuideFilter

private val RowShape = RoundedCornerShape(9.dp)

/** A row, white with focus. The highlight snaps: a fade would draw the text anew in every frame of it. */
@Composable
private fun ListRow(
    modifier: Modifier,
    current: Boolean,
    onClick: () -> Unit,
    padding: PaddingValues = PaddingValues(horizontal = 10.dp),
    content: @Composable RowScope.(ink: Color, focused: Boolean) -> Unit,
) {
    // Not from the interactions: a row that takes the place of a focused one has focus before they are read.
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .fillMaxWidth()
            .background(if (focused) Color.White else if (current) Color(0x1FFFFFFF) else Color.Transparent, RowShape)
            .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { selected = current }
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content(if (focused) TvPlayerChrome.Ink else Color.White, focused) }
}

/** A channel, what is on, and on the selected one what Right opens. */
@Composable
internal fun TvListChannelRow(
    /** Null while the row is being read. */
    entry: OnNowEntry?,
    watching: Boolean,
    nowMs: Long,
    format: LiveTvFormat,
    modifier: Modifier,
    onClick: () -> Unit,
) = ListRow(modifier.height(57.dp).alpha(if (entry?.channel?.cannotPlay == true) 0.55f else 1f), watching, onClick, PaddingValues(start = 7.dp, end = 5.dp)) { ink, focused ->
    if (entry == null) {
        LivePlaceholder(Modifier.size(31.dp))
        LivePlaceholder(Modifier.size(170.dp, 14.dp))
        return@ListRow
    }
    val channel = entry.channel
    val onAir = entry.now?.takeIf { nowMs in it.startMs until it.endMs }
    val spoken = format.cardDescription(entry)
    val faint = ink.copy(alpha = 0.78f)
    LiveTvChannelTile(channel, 31.dp)
    Column(Modifier.weight(1f).clearAndSetSemantics { contentDescription = spoken }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                channel.number?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = TvPlayerType.Figures.copy(color = faint, fontWeight = FontWeight.Bold), maxLines = 1)
                }
                Text(
                    channel.name, style = TvPlayerType.RowDetail.copy(color = faint), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (channel.favorite) Icon(
                    Icons.Rounded.Star, contentDescription = null,
                    tint = if (focused) Color(0xFF885400) else Color(0xFFFFCD57), modifier = Modifier.size(13.dp),
                )
            }
            val status = if (watching) stringResource(R.string.tv_player_watching) else onAir?.let { format.timeLeft(it.endMs, nowMs) }
            if (status != null) Text(status, style = TvPlayerType.Figures.copy(color = faint), maxLines = 1)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(
                // Found by what comes on later: that is what the viewer looked for.
                if (channel.cannotPlay) stringResource(R.string.tv_live_unplayable) else format.upcomingMatch(channel, nowMs) ?: entry.now?.heading ?: format.nothingOn(entry),
                style = TvPlayerType.ButtonLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (focused && entry.next != null) Text(
                stringResource(R.string.home_addRow_sectionSchedule),
                style = TvPlayerType.RowDetail.copy(color = ink.copy(alpha = 0.66f), fontWeight = FontWeight.SemiBold), maxLines = 1,
            )
        }
        ProgressLine(onAir?.progress(nowMs), ink)
    }
    // Its room is kept on every row, so the bars keep their length.
    Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
        if (focused && entry.next != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = ink, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun ProgressLine(progress: Float?, ink: Color) = Box(
    Modifier.padding(top = 3.dp).fillMaxWidth().height(2.5.dp)
        .background(if (progress == null) Color.Transparent else ink.copy(alpha = 0.22f), CircleShape),
) {
    if (progress != null) Box(Modifier.fillMaxWidth(progress).fillMaxHeight().background(LiveRed, CircleShape))
}

@Composable
internal fun TvListHeading(title: String, count: Int?) = Row(
    Modifier.fillMaxWidth().padding(start = 17.dp, end = 17.dp, top = 22.dp, bottom = 8.dp).heightIn(min = 24.dp),
    verticalAlignment = Alignment.Bottom,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
) {
    Text(
        title, style = TvPlayerType.Title.copy(fontSize = 18.sp, lineHeight = 23.sp), maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f).semantics { heading() },
    )
    if (count != null) Text(LocaleFormat.integer(count), style = TvPlayerType.Figures, maxLines = 1)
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
    takeFocus: Boolean,
    onFocus: (Boolean) -> Unit,
    onDown: () -> Unit,
) = Box(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 15.dp, bottom = 8.dp).onFocusChanged { onFocus(it.hasFocus) }) {
    LiveSearch(text, onChange, tv = true, onCancel = null, takeFocus = takeFocus, onDown = onDown)
}

/** In place of a list. Something has to hold focus for the menu and Back. */
@Composable
internal fun TvListMessage(text: String, action: String?, focus: Modifier, onClick: () -> Unit) = Column(
    Modifier.fillMaxSize().padding(horizontal = 17.dp, vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
) {
    if (action == null) {
        ListRow(focus.padding(vertical = 4.dp), false, onClick) { ink, _ -> Text(text, style = TvPlayerType.Row.copy(color = ink)) }
    } else {
        Text(text, style = TvPlayerType.Row)
        ListRow(focus.height(36.dp), true, onClick) { ink, _ -> Text(action, style = TvPlayerType.ButtonLabel.copy(color = ink)) }
    }
}

internal data class TvListName(val filter: GuideFilter, val name: String, val count: Int)

/** Every group or collection, by name, with a search over them. */
@Composable
internal fun TvListNames(
    title: String,
    names: List<TvListName>,
    inUse: GuideFilter,
    query: String,
    onQuery: (String) -> Unit,
    onField: (Boolean) -> Unit,
    first: Modifier,
    onDown: () -> Unit,
    onChoose: (GuideFilter) -> Unit,
) = Column(Modifier.fillMaxSize()) {
    TvListHeading(title, names.size)
    TvListField(query, onQuery, takeFocus = false, onField, onDown)
    val words = query.split(' ').filter(String::isNotBlank)
    val shown = remember(names, query) { names.filter { entry -> words.all { entry.name.contains(it, ignoreCase = true) } } }
    // Opens on the one in use.
    val start = remember(shown) { shown.indexOfFirst { it.filter == inUse }.coerceAtLeast(0) }
    if (shown.isEmpty()) return@Column TvListMessage(stringResource(R.string.search_empty), stringResource(R.string.filters_clear), first) { onQuery("") }
    LazyColumn(
        state = androidx.compose.foundation.lazy.rememberLazyListState(start),
        contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 22.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        itemsIndexed(shown, key = { _, it -> it.filter.toString() }) { index, entry ->
            ListRow((if (index == start) first else Modifier).height(40.dp), entry.filter == inUse, { onChoose(entry.filter) }) { ink, _ ->
                Text(
                    entry.name, style = TvPlayerType.ButtonLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(LocaleFormat.integer(entry.count), style = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.7f)), maxLines = 1)
            }
        }
    }
}

/** What one channel shows now and next. Only the one on now can be watched. */
@Composable
internal fun TvListSchedule(entry: OnNowEntry, rest: TvListRest, host: LiveTvList, first: Modifier, onWatch: () -> Unit) =
    Column(Modifier.fillMaxSize()) {
        val format = host.format
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 17.dp, top = 19.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, null, tint = Color.White.copy(alpha = 0.75f), modifier = Modifier.size(20.dp))
            LiveTvChannelTile(entry.channel, 26.dp)
            Text(
                entry.channel.name, style = TvPlayerType.Title.copy(fontSize = 18.sp, lineHeight = 23.sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() },
            )
        }
        val following = rest.aboutOf(entry)?.following
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 10.dp).padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ProgramRow(
                stringResource(R.string.tv_guide_onNow), entry.now?.heading ?: format.nothingOn(entry),
                entry.now?.let { format.timeLeft(it.endMs, host.now) },
                first.onFocusChanged { if (it.isFocused) rest.cell = null }, onWatch,
            )
            following?.forEach { cell ->
                ProgramRow(
                    format.time(cell.startMs), format.cellTitle(cell), format.runtime(((cell.endMs - cell.startMs) / 60_000).toInt()),
                    Modifier.onFocusChanged { if (it.isFocused) rest.cell = cell }, onClick = {},
                )
            }
        }
    }

@Composable
private fun ProgramRow(time: String, title: String, trailing: String?, modifier: Modifier, onClick: () -> Unit) =
    ListRow(modifier.height(46.dp), false, onClick) { ink, _ ->
        val faint = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.75f))
        Text(time, style = faint, maxLines = 1, modifier = Modifier.width(71.dp))
        Text(
            title, style = TvPlayerType.ButtonLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) Text(trailing, style = faint, maxLines = 1)
    }

/** Icons at the edge, one for each section. Left widens it over the channels, with names. */
@Composable
internal fun TvListMenu(
    open: Boolean,
    current: TvListMenuEntry,
    hasRecent: Boolean,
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
    }
    if (!open) {
        val label = stringResource(R.string.tv_guide_filterLabel)
        val used = (current as? TvListMenuEntry.Listed)?.filter
        Column(
            modifier.width(LiveTvListMetrics.Rail).fillMaxHeight().background(MenuFill).padding(top = 22.dp)
                // One button for TalkBack. The remote's Left does the same.
                .clearAndSetSemantics {
                    contentDescription = label
                    role = Role.Button
                    onClick { onWiden(); true }
                },
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            top.forEach { RailIcon(it.icon, it == current) }
            if (collections.isNotEmpty()) {
                Divider(15.dp)
                RailIcon(Icons.Rounded.Layers, used is GuideFilter.Collection)
            }
            if (groups.isNotEmpty()) {
                Divider(15.dp)
                RailIcon(Icons.Rounded.Folder, used is GuideFilter.Group)
            }
        }
        return
    }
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
        MenuRow(entry, entry == current, lineup, spot) { onChoose(entry) }
    }
    Column(
        modifier.width(LiveTvListMetrics.WideRail).fillMaxHeight().background(MenuFill)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        top.forEach { row(it) }
        Section(stringResource(R.string.tv_collections_title), collections, row)
        Section(stringResource(R.string.tv_player_groups), groups, row)
        if (offersHideTips) {
            Divider(3.dp)
            row(TvListMenuEntry.HideTips)
        }
    }
}

@Composable
private fun Section(title: String, entries: List<TvListMenuEntry>, row: @Composable (TvListMenuEntry) -> Unit) {
    if (entries.isEmpty()) return
    Divider(3.dp)
    Text(
        title, style = TvPlayerType.RowDetail.copy(fontWeight = FontWeight.SemiBold),
        maxLines = 1, modifier = Modifier.padding(start = 11.dp, bottom = 2.dp).semantics { heading() },
    )
    entries.forEach { row(it) }
}

@Composable
private fun Divider(inset: androidx.compose.ui.unit.Dp) =
    Box(Modifier.padding(horizontal = inset, vertical = 5.dp).fillMaxWidth().height(1.dp).background(Color(0x2EFFFFFF)))

@Composable
private fun RailIcon(icon: ImageVector, on: Boolean) = Box(
    Modifier.size(40.dp, 34.dp).background(if (on) Color(0x24FFFFFF) else Color.Transparent, RowShape), contentAlignment = Alignment.Center,
) { Icon(icon, null, tint = Color.White.copy(alpha = if (on) 1f else 0.7f), modifier = Modifier.size(19.dp)) }

@Composable
private fun MenuRow(entry: TvListMenuEntry, current: Boolean, lineup: TvLineup, modifier: Modifier, onClick: () -> Unit) =
    ListRow(modifier.height(33.dp), current, onClick) { ink, _ ->
        // The names of a section stand without the section's icon.
        val listed = (entry as? TvListMenuEntry.Listed)?.filter
        if (listed !is GuideFilter.Collection && listed !is GuideFilter.Group &&
            entry != TvListMenuEntry.EveryCollection && entry != TvListMenuEntry.EveryGroup
        ) Icon(entry.icon, null, tint = ink, modifier = Modifier.size(17.dp))
        Text(
            when (entry) {
                TvListMenuEntry.Search -> stringResource(R.string.nav_search)
                TvListMenuEntry.Recent -> stringResource(R.string.setup_recent)
                is TvListMenuEntry.Listed -> scopeName(entry.filter, false, lineup.collections)
                TvListMenuEntry.EveryCollection -> stringResource(R.string.tv_player_allCollections)
                TvListMenuEntry.EveryGroup -> stringResource(R.string.tv_player_allGroups)
                TvListMenuEntry.HideTips -> stringResource(R.string.tv_player_hideTips)
            },
            style = TvPlayerType.ButtonLabel.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        val more = when (entry) {
            TvListMenuEntry.EveryCollection -> lineup.collections.size
            TvListMenuEntry.EveryGroup -> lineup.groups.size
            else -> null
        }
        if (more != null) {
            Text(LocaleFormat.integer(more), style = TvPlayerType.Figures.copy(color = ink.copy(alpha = 0.7f)), maxLines = 1)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = ink.copy(alpha = 0.7f), modifier = Modifier.size(16.dp))
        }
    }

private val TvListMenuEntry.icon: ImageVector
    get() = when (this) {
        TvListMenuEntry.Search -> Icons.Rounded.Search
        TvListMenuEntry.Recent -> Icons.Rounded.Schedule
        is TvListMenuEntry.Listed -> if (filter == GuideFilter.Favorites) Icons.Rounded.StarBorder else Icons.AutoMirrored.Rounded.List
        TvListMenuEntry.EveryCollection -> Icons.Rounded.Layers
        TvListMenuEntry.EveryGroup -> Icons.Rounded.Folder
        TvListMenuEntry.HideTips -> Icons.Rounded.Close
    }

private val MenuFill = Color(0xFF1D1F25)

/** Beside the list: the tip over the picture, and under it what the selected channel or program is about. */
@Composable
internal fun BoxScope.TvListDetails(host: LiveTvList, rest: TvListRest, showsTip: Boolean, direction: LayoutDirection) = Column(
    Modifier.align(AbsoluteAlignment.TopRight).fillMaxSize().absolutePadding(left = LiveTvListMetrics.Width),
) {
    Box(Modifier.fillMaxWidth().height(LiveTvListMetrics.PictureTop).padding(start = 15.dp), contentAlignment = Alignment.CenterStart) {
        if (showsTip) Text(stringResource(R.string.tv_player_holdTip), style = TvPlayerType.RowDetail, maxLines = 1)
    }
    Spacer(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
    val entry = rest.entry ?: return@Column
    val cell = rest.cell
    val about = rest.aboutOf(entry)
    val format = host.format
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        Column(
            Modifier.fillMaxSize().padding(start = 15.dp, end = 30.dp, top = 13.dp).semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                cell?.let(format::cellTitle) ?: entry.now?.heading ?: format.nothingOn(entry),
                style = TvPlayerType.Title.copy(fontSize = 17.sp, lineHeight = 21.sp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val time = cell?.let { format.timeRange(it.startMs, it.endMs) } ?: entry.now?.let { format.timeRange(it.startMs, it.endMs) }
            Text(
                listOfNotNull(entry.channel.name, time).joinToString(" · "), style = TvPlayerType.RowDetail,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            val text = if (cell != null) cell.program?.let { it.description ?: rest.programs[it.id] } else about?.description ?: entry.now?.summary?.overview
            if (!text.isNullOrBlank()) Text(
                text, style = TvPlayerType.Body.copy(fontSize = 14.sp, lineHeight = 18.sp, color = Color.White.copy(alpha = 0.86f)),
                maxLines = if (cell == null) 2 else 5, overflow = TextOverflow.Ellipsis,
            )
            val next = about?.following?.take(2).orEmpty()
            if (cell == null && next.isNotEmpty()) {
                Text(
                    stringResource(R.string.home_addRow_sectionSchedule),
                    style = TvPlayerType.RowDetail.copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.padding(top = 4.dp),
                )
                next.forEach { NextLine(it, format) }
            }
        }
    }
}

@Composable
private fun NextLine(cell: GuideCell, format: LiveTvFormat) = Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(format.time(cell.startMs), style = TvPlayerType.Figures, maxLines = 1)
    Text(format.cellTitle(cell), style = TvPlayerType.ButtonLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

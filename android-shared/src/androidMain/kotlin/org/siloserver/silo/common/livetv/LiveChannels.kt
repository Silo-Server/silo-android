package org.siloserver.silo.common.livetv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.R
import org.siloserver.silo.livetv.OnNowEntry
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.livetv.indexOf
import org.siloserver.silo.viewmodel.searchWords
import org.siloserver.silo.livetv.TvLineup
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.viewmodel.GuideFilter
import org.siloserver.silo.viewmodel.asListFilter

data class ChannelFilter(val title: String, val filter: GuideFilter)

@Composable
fun channelFilters(lineup: TvLineup): List<ChannelFilter> {
    val all = stringResource(R.string.tv_guide_all)
    val favorites = stringResource(R.string.tv_guide_favorites)
    return remember(lineup, all, favorites) {
        buildList {
            add(ChannelFilter(all, GuideFilter.All))
            add(ChannelFilter(favorites, GuideFilter.Favorites))
            lineup.collections.forEach { add(ChannelFilter(it.name, GuideFilter.Collection(it.id))) }
            lineup.groups.forEach { add(ChannelFilter(it.name, GuideFilter.Group(it.name))) }
        }
    }
}

@Composable
fun LiveAction(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    tv: Boolean = false,
    selected: Boolean = false,
    showLabel: Boolean = false,
    showChevron: Boolean = false,
    /** As high as the controls above Apple TV's guide. */
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val tint = if (focused) Color.Black else Color.White
    Box(
        modifier.onFocusChanged { focused = it.isFocused }.clip(CircleShape)
            .background(when {
                focused -> Color.White
                selected -> Color(0xFF595B68)
                else -> Color(0xBD292A30)
            })
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .then(if (compact) Modifier.height(28.dp) else if (tv) Modifier.height(36.dp).widthIn(min = 36.dp) else Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null && !showLabel) {
            Image(icon, label, Modifier.size(if (tv) 20.dp else 23.dp), colorFilter = ColorFilter.tint(tint))
        } else {
            Row(
                Modifier.padding(horizontal = if (icon == null || compact) 13.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 6.dp),
            ) {
                if (icon != null) Image(icon, null, Modifier.size(if (compact) 14.dp else 18.dp), colorFilter = ColorFilter.tint(tint))
                LiveText(label, Modifier.weight(1f, fill = false), tint, if (compact) 13 else if (tv) 14 else 15, bold = true)
                if (showChevron) Image(Icons.Rounded.ExpandMore, null, Modifier.size(if (compact) 14.dp else 16.dp), colorFilter = ColorFilter.tint(tint))
            }
        }
    }
}

@Composable
fun LiveText(text: String, modifier: Modifier = Modifier, color: Color = Color.White, size: Int = 15, bold: Boolean = false) {
    BasicText(text, modifier, style = TextStyle(color, size.sp, if (bold) FontWeight.Bold else FontWeight.Normal),
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
fun LiveSearch(
    value: String,
    onChange: (String) -> Unit,
    tv: Boolean,
    /** Null in a menu that closes by itself. */
    onCancel: (() -> Unit)?,
    /** False when the field was already open: the viewer returned to its results. */
    takeFocus: Boolean = true,
    onDown: (() -> Unit)? = null,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val field = remember { FocusRequester() }
    val clear = remember { FocusRequester() }
    val cancel = remember { FocusRequester() }
    val label = stringResource(R.string.nav_search)
    val towardsButtons =
        if (LocalLayoutDirection.current == LayoutDirection.Rtl) Key.DirectionLeft else Key.DirectionRight
    var focused by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BasicTextField(
            value, onValueChange = { onChange(it.take(MAX_SEARCH)) }, singleLine = true,
            modifier = Modifier.weight(1f).focusRequester(field).onPreviewKeyEvent { event ->
                if (!tv) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown -> {
                        if (onDown == null) return@onPreviewKeyEvent false
                        if (event.type == KeyEventType.KeyDown) {
                            keyboard?.hide()
                            onDown()
                        }
                    }
                    towardsButtons -> if (event.type == KeyEventType.KeyDown) {
                        if (value.isNotEmpty()) clear.requestFocus() else if (onCancel != null) cancel.requestFocus()
                    }
                    else -> return@onPreviewKeyEvent false
                }
                true
            }.onFocusChanged { focused = it.isFocused }
                .background(Color(0xFF25262D), CircleShape)
                .border(if (focused) 2.dp else 1.dp, if (focused) Color.White else Color(0xFF555660), CircleShape)
                .padding(horizontal = 16.dp, vertical = 9.dp).semantics { contentDescription = label },
            textStyle = TextStyle(Color.White, 16.sp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            cursorBrush = SolidColor(Color(0xFF9FC8FF)),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) LiveText(label, color = Color.LightGray)
                    inner()
                }
            },
        )
        if (value.isNotEmpty()) LiveAction(stringResource(R.string.filters_clear), Modifier.focusRequester(clear), icon = Icons.Rounded.Clear, tv = tv) {
            onChange("")
            field.requestFocus()
        }
        if (onCancel != null) LiveAction(stringResource(R.string.common_cancel), Modifier.focusRequester(cancel), tv = tv, onClick = onCancel)
    }
    LaunchedEffect(Unit) { if (takeFocus) field.requestFocus() }
}

// The server reads no longer search than this.
private const val MAX_SEARCH = 200

/** The channels under or beside the player: any filter or search of the lineup, read as it is scrolled. */
@Composable
fun LiveChannels(
    viewer: LiveViewer,
    store: LiveTvStore,
    lineup: TvLineup,
    format: LiveTvFormat,
    now: Long,
    tv: Boolean,
    onPick: (TvChannel) -> Unit,
    onDone: (() -> Unit)?,
    backHandler: @Composable (Boolean, () -> Unit) -> Unit,
) {
    val options = channelFilters(lineup)
    var selection by remember(viewer) { mutableStateOf(viewer.drawerFilter.takeIf { tv } ?: options.first()) }
    val choice = options.firstOrNull { it.filter == selection.filter } ?: options.first()
    var searching by remember { mutableStateOf(false) }
    var query by remember(viewer) { mutableStateOf(if (tv) viewer.drawerQuery else "") }
    if (tv) SideEffect {
        viewer.drawerFilter = choice
        viewer.drawerQuery = query
    }
    val filter = remember { FocusRequester() }
    val active = remember { FocusRequester() }
    val results = remember { FocusRequester() }
    val selected = viewer.channel?.id
    val directory = remember(viewer, store) { viewer.directory(store) }
    val state by directory.state.collectAsState()
    val window = state.window
    val list = rememberLazyListState()
    val words = searchWords(query)
    // The station the list was last opened at, whether or not the list holds it.
    var openedAt by remember(directory) { mutableStateOf<String?>(null) }
    var opened by remember(directory) { mutableStateOf(false) }
    // The list opens at the tuned station. A search starts at its best match.
    LaunchedEffect(directory, choice.filter, words) {
        if (words.isNotEmpty()) delay(250)
        openedAt = selected
        directory.open(choice.filter.asListFilter(words), selected.takeIf { words.isEmpty() })
        opened = true
    }
    // Nothing is read before the list knows where to open, or while it is off screen.
    LifecycleStartEffect(directory, opened) {
        directory.setActive(opened)
        onStopOrDispose { directory.setActive(false) }
    }
    // The row the remote is on, and the one it must be put on.
    var focusedRow by remember { mutableStateOf<Int?>(null) }
    var focusRow by remember { mutableStateOf<Int?>(null) }
    FollowList(window?.move, { list.requestScrollToItem(it) }) { rows ->
        list.requestScrollToItem((list.firstVisibleItemIndex + rows).coerceAtLeast(0), list.firstVisibleItemScrollOffset)
        focusedRow?.let { focusRow = it + rows }
    }
    LaunchedEffect(list, directory) {
        snapshotFlow { list.rowsOnScreen?.let { it to focusedRow } }.filterNotNull().collect { (rows, focused) ->
            directory.look(rows.first, rows.last, focused?.takeIf { it in rows } ?: rows.first)
        }
    }
    fun cancelSearch() {
        query = ""
        searching = false
    }
    backHandler(searching, ::cancelSearch)
    // A newly tuned station, or a newly opened list, shows the station. A refresh never moves focus.
    val nothing = window == null || window.total == 0
    LaunchedEffect(selected, nothing, searching, window?.move?.opened) {
        if (searching) return@LaunchedEffect
        if (nothing) {
            if (tv) filter.requestFocus()
            return@LaunchedEffect
        }
        val row = window?.indexOf(selected) ?: -1
        if (row < 0 && words.isEmpty() && selected != openedAt) {
            // Tuned with the channel keys to a station outside the rows held.
            openedAt = selected
            directory.open(choice.filter.asListFilter(), selected)
            return@LaunchedEffect
        }
        if (row >= 0 && list.rowsOnScreen?.contains(row) == false) list.scrollToItem(row)
        if (tv) focusRow = if (row >= 0) row else list.firstVisibleItemIndex
    }
    LaunchedEffect(focusRow) {
        val row = focusRow ?: return@LaunchedEffect
        if (tv) {
            if (list.rowsOnScreen?.contains(row) != true) list.scrollToItem(row)
            snapshotFlow { list.rowsOnScreen?.contains(row) == true }.first { it }
            active.requestFocus()
        }
        focusRow = null
    }
    Column(
        Modifier.fillMaxSize().background(Color(0xFF101116))
            .padding(horizontal = if (tv) 18.dp else 14.dp, vertical = 8.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth < 390.dp || LocalDensity.current.fontScale > 1.15f
            val title = stringResource(R.string.tv_player_channels)
            val iconSearch = !tv && (maxWidth < 290.dp || LocalDensity.current.fontScale > 1.15f)
            val filterWidth = when {
                iconSearch -> (maxWidth - 56.dp).coerceAtLeast(48.dp)
                compact -> maxWidth * .60f
                else -> 152.dp
            }
            @Composable fun Heading(modifier: Modifier) {
                LiveText(title, modifier.semantics { heading() }, size = if (tv) 22 else 19, bold = true)
            }
            @Composable fun Done() {
                if (onDone != null) LiveAction(stringResource(R.string.common_done), tv = tv, onClick = onDone)
            }
            @Composable fun Filter() {
                LiveFilterMenu(
                    choices = options, selected = choice, tv = tv, onChoose = { selection = it },
                    modifier = Modifier.focusRequester(filter).widthIn(max = filterWidth),
                )
            }
            if (tv) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Heading(Modifier.weight(1f))
                        if (searching) Filter()
                        Done()
                    }
                    if (searching) {
                        LiveSearch(query, { query = it }, true, ::cancelSearch, onDown = results::requestFocus)
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Filter()
                            LiveAction(
                                query.ifBlank { stringResource(R.string.nav_search) }, Modifier.weight(1f, fill = false),
                                Icons.Rounded.Search, tv = true, showLabel = true, selected = query.isNotBlank(),
                            ) { searching = true }
                            if (query.isNotBlank()) LiveAction(
                                stringResource(R.string.search_clear), icon = Icons.Rounded.Clear, tv = true, onClick = ::cancelSearch,
                            )
                        }
                    }
                }
            } else if (searching) {
                Column {
                    if (choice != options.first()) {
                        LiveText(
                            stringResource(R.string.tv_guide_filterLabel) + " · " + choice.title,
                            Modifier.padding(bottom = 4.dp), color = Color.LightGray, size = 14,
                        )
                    }
                    LiveSearch(query, { query = it }, tv, ::cancelSearch)
                }
            } else {
                Column {
                    if (compact) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Heading(Modifier.weight(1f))
                            Done()
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = if (tv) 48.dp else 54.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!compact) Heading(Modifier.weight(1f))
                        Filter()
                        LiveAction(
                            stringResource(R.string.nav_search), Modifier.widthIn(max = 112.dp),
                            Icons.Rounded.Search, tv, showLabel = !iconSearch,
                        ) { searching = true }
                        if (!compact) Done()
                    }
                }
            }
        }
        Spacer(Modifier.fillMaxWidth().padding(vertical = 5.dp).height(1.dp).background(Color.White.copy(alpha = .14f)))
        if (nothing) {
            val offline = window == null && state.failed
            val message = when {
                offline -> R.string.tv_onNow_loadFailed
                window == null -> R.string.tv_onNow_loading
                query.isNotBlank() -> if (state.partial) R.string.tv_search_checkingPrograms else R.string.search_empty
                choice.filter == GuideFilter.Favorites -> R.string.tv_guide_emptyFavorites_title
                choice.filter is GuideFilter.Collection -> R.string.tv_guide_emptyCollection_title
                else -> R.string.tv_guide_empty_title
            }
            Column(Modifier.focusRequester(results).fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BasicText(stringResource(message), style = TextStyle(color = Color.White, fontSize = 15.sp))
                when {
                    offline -> LiveAction(stringResource(R.string.common_retry), tv = tv, onClick = directory::retry)
                    window == null -> Unit
                    query.isNotBlank() -> LiveAction(stringResource(R.string.filters_clear), tv = tv) { cancelSearch() }
                    choice != options.first() -> LiveAction(stringResource(R.string.filters_reset), tv = tv) { selection = options.first() }
                }
            }
        } else {
            LazyColumn(modifier = Modifier.focusRequester(results), state = list, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                // Rows are named by their place, so a row keeps the remote's focus while its channel is read.
                items(window?.total ?: 0) { index ->
                    val entry = window?.get(index)
                    ChannelRow(
                        entry, format, now, entry != null && entry.channel.id == selected,
                        Modifier.then(if (index == focusRow) Modifier.focusRequester(active) else Modifier)
                            .onFocusChanged {
                                if (it.isFocused) focusedRow = index else if (focusedRow == index) focusedRow = null
                            },
                        onPick,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(
    /** Null while the row is being read. */
    entry: OnNowEntry?, format: LiveTvFormat, now: Long, playing: Boolean,
    modifier: Modifier, onPick: (TvChannel) -> Unit,
) {
    var focus by remember { mutableStateOf(false) }
    val color = if (focus) Color.Black else Color.White
    val channel = entry?.channel
    val show = entry?.now
    val onAir = show?.takeIf { now in it.startMs until it.endMs }
    val loading = stringResource(R.string.tv_onNow_loading)
    Row(
        modifier.fillMaxWidth().onFocusChanged { focus = it.isFocused }.clip(RoundedCornerShape(10.dp))
            .background(if (focus) Color.White else if (playing) Color(0xFF30343F) else Color.Transparent)
            .clickable(role = Role.Button) { channel?.let(onPick) }
            .semantics {
                selected = playing
                if (channel == null) contentDescription = loading
            }
            .alpha(if (channel?.cannotPlay == true) .55f else 1f)
            .padding(9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (channel == null) {
            LivePlaceholder(Modifier.size(34.dp))
            Column(Modifier.padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LivePlaceholder(Modifier.size(110.dp, 12.dp))
                LivePlaceholder(Modifier.size(170.dp, 14.dp))
            }
            return@Row
        }
        LiveTvChannelTile(channel, 34.dp)
        Column(Modifier.padding(start = 10.dp).weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (playing && (show != null || channel.mode == "live")) Image(
                    Icons.Rounded.GraphicEq, null, Modifier.size(17.dp),
                    colorFilter = ColorFilter.tint(if (focus) Color(0xFFA71128) else Color(0xFFFF7086)),
                )
                if (channel.favorite) Image(
                    Icons.Rounded.Star, stringResource(R.string.tv_guide_spoken_favorite), Modifier.size(15.dp),
                    colorFilter = ColorFilter.tint(if (focus) Color(0xFF885400) else Color(0xFFFFCD57)),
                )
                LiveText(LiveTvFormat.channelName(channel), Modifier.weight(1f), color.copy(alpha = .82f), 14)
                onAir?.let { format.timeLeft(it.endMs, now) }?.let { LiveText(it, color = color, size = 13) }
            }
            val upcoming = format.upcomingMatch(channel, now)
            when {
                channel.cannotPlay -> LiveText(stringResource(R.string.tv_live_unplayable), color = color)
                // Found by what comes on later: that is what the viewer looked for.
                upcoming != null -> LiveText(upcoming, color = color, bold = true)
                show != null -> MarkedTitle(show.mark(now), color = color) { LiveText(show.heading, it, color = color, bold = true) }
                entry.noListing -> LiveText(stringResource(R.string.tv_guide_noListings), color = color.copy(alpha = .7f))
                else -> LiveText(stringResource(R.string.tv_guide_nothingScheduled), color = color, bold = true)
            }
            if (onAir != null) Box(
                Modifier.fillMaxWidth().padding(top = 5.dp).height(3.dp).clip(CircleShape).background(color.copy(alpha = .18f)),
            ) {
                val progress = if (focus) Color.Black else LiveTvChannelColors.accent(channel)
                Box(Modifier.fillMaxWidth(onAir.progress(now)).fillMaxHeight().background(progress))
            }
        }
    }
}

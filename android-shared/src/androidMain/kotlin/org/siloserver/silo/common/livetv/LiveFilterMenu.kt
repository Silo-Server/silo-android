package org.siloserver.silo.common.livetv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.R
import org.siloserver.silo.viewmodel.GuideFilter

private val ChannelFilter.icon: ImageVector
    get() = when (filter) {
        is GuideFilter.Group -> Icons.Rounded.Tv
        is GuideFilter.Collection -> Icons.Rounded.Folder
        GuideFilter.Favorites -> Icons.Rounded.Star
        GuideFilter.All -> Icons.Rounded.FilterList
    }

/** A separate focus window keeps menu navigation out of the guide grid and player controls. */
@Composable
fun LiveFilterMenu(
    choices: List<ChannelFilter>,
    selected: ChannelFilter,
    tv: Boolean,
    onChoose: (ChannelFilter) -> Unit,
    modifier: Modifier = Modifier,
    onCollections: (() -> Unit)? = null,
    onHideCollection: (() -> Unit)? = null,
    onExpandedChange: (Boolean) -> Unit = {},
    /** What opens the menu, in place of the usual button. */
    trigger: (@Composable (open: () -> Unit) -> Unit)? = null,
) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.tv_guide_filterLabel)
    fun setOpen(value: Boolean) {
        open = value
        onExpandedChange(value)
    }
    if (trigger != null) trigger { setOpen(true) }
    else LiveAction(selected.title, modifier, selected.icon, tv, showLabel = true, showChevron = true) { setOpen(true) }
    if (!open) return
    Dialog(onDismissRequest = { setOpen(false) }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(18.dp)
        // A source can bring hundreds of groups: then the menu can be searched by name.
        var query by remember { mutableStateOf("") }
        val shown = remember(choices, query) { choices.filter { it.title.contains(query.trim(), ignoreCase = true) } }
        val index = shown.indexOf(selected).coerceAtLeast(0)
        val list = rememberLazyListState(initialFirstVisibleItemIndex = (index - 2).coerceAtLeast(0))
        val current = remember { FocusRequester() }
        val results = remember { FocusRequester() }
        Column(
            Modifier.safeDrawingPadding().padding(16.dp).width(if (tv) 328.dp else 344.dp)
                .heightIn(max = if (tv) 424.dp else 520.dp)
                .clip(shape).background(Color(0xFF18191F)).border(1.dp, Color(0xFF3D3E46), shape)
                .padding(10.dp).semantics { paneTitle = label },
        ) {
            LiveText(label, Modifier.padding(horizontal = 10.dp, vertical = 8.dp).semantics { heading() }, size = 17, bold = true)
            if (choices.size > SEARCHED_MENU_SIZE) {
                LiveSearch(query, { query = it }, tv, onCancel = null, takeFocus = false, onDown = results::requestFocus)
            }
            LazyColumn(state = list, modifier = Modifier.weight(1f, fill = false).focusRequester(results)) {
                itemsIndexed(shown) { i, option ->
                    val starts = i == 0 || query.isBlank() && i == 2 || option.filter is GuideFilter.Group && shown[i - 1].filter !is GuideFilter.Group
                    if (starts) FilterDivider()
                    FilterRow(
                        option.title, option.icon, tv,
                        modifier = if (i == index) Modifier.focusRequester(current) else Modifier,
                        checked = option == selected,
                    ) {
                        setOpen(false)
                        onChoose(option)
                    }
                }
                if (onHideCollection != null && selected.filter is GuideFilter.Collection) item {
                    FilterDivider()
                    FilterRow(stringResource(R.string.tv_guide_hideCollection), Icons.Rounded.VisibilityOff, tv) {
                        setOpen(false)
                        onHideCollection()
                    }
                }
                if (onCollections != null) item {
                    FilterDivider()
                    FilterRow(stringResource(R.string.tv_guide_collections), Icons.Rounded.Layers, tv) {
                        setOpen(false)
                        onCollections()
                    }
                }
            }
        }
        if (tv) LaunchedEffect(Unit) {
            if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
            snapshotFlow { list.layoutInfo.visibleItemsInfo.any { it.index == index } }.first { it }
            current.requestFocus()
        }
    }
}

// More choices than fit on a screen or two.
private const val SEARCHED_MENU_SIZE = 24

@Composable
private fun FilterDivider() {
    Spacer(Modifier.padding(vertical = 4.dp, horizontal = 8.dp).fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = .14f)))
}

@Composable
private fun FilterRow(
    title: String,
    icon: ImageVector,
    tv: Boolean,
    modifier: Modifier = Modifier,
    checked: Boolean? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val color = if (focused) Color.Black else Color.White
    Row(
        modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.clip(RoundedCornerShape(10.dp))
            .background(if (focused) Color.White else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (checked != null) selected = checked }
            .heightIn(min = if (tv) 36.dp else 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(icon, null, Modifier.size(19.dp), colorFilter = ColorFilter.tint(color))
        BasicText(
            title, Modifier.weight(1f), TextStyle(color = color, fontSize = 16.sp),
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (checked == true) Image(Icons.Rounded.Check, null, Modifier.size(20.dp), colorFilter = ColorFilter.tint(color))
    }
}

package org.siloserver.silo.tv.ui.screens.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.sectionTitle
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.rememberViewerAccessKey
import org.siloserver.silo.common.ui.settings.description
import org.siloserver.silo.common.ui.settings.label
import org.siloserver.silo.common.ui.settings.rememberSectionLibraries
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.tv.ui.components.TvDialogOption
import org.siloserver.silo.tv.ui.components.TvOptionDialog
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvFrameRelocationMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent
import org.siloserver.silo.tv.ui.util.visibleOnTv
import org.siloserver.silo.viewmodel.HomeSectionsEditorViewModel
import org.siloserver.silo.viewmodel.HomeSwitch
import org.siloserver.silo.viewmodel.SectionPageEditor

@Composable
internal fun TvHomeSectionsEditor(
    showAudiobooks: Boolean,
    onDismiss: () -> Unit,
    viewModel: HomeSectionsEditorViewModel = koinViewModel(),
) {
    val identities: IdentityTransitionBarrier = koinInject()
    val generation by identities.generation.collectAsState()
    val access = rememberViewerAccessKey(koinInject())
    key(viewModel, generation, access) {
        SectionPagesDialog(viewModel, generation, showAudiobooks, onDismiss)
    }
}

@Composable
private fun SectionPagesDialog(
    viewModel: HomeSectionsEditorViewModel,
    generation: Long,
    showAudiobooks: Boolean,
    onDismiss: () -> Unit,
) {
    val pages = remember { viewModel.pages(profileId = null, generation = generation) }
    DisposableEffect(pages) { onDispose { pages.cancelReads() } }
    var refresh by remember { mutableIntStateOf(0) }
    val result = rememberSectionLibraries(showAudiobooks, refresh, koinInject())
    val libraries = remember(result.items) { result.items.visibleOnTv() }
    var selectedId by remember { mutableStateOf<Int?>(null) }
    val selected = libraries.find { it.id == selectedId }
    val editor = remember(selected?.id) { pages.page(selected?.id) }
    LaunchedEffect(editor) { editor.loadIfNeeded() }
    var closing by remember { mutableStateOf(false) }
    var failedPage by remember { mutableStateOf<SectionPageEditor?>(null) }
    LaunchedEffect(closing) {
        if (!closing) return@LaunchedEffect
        val failed = pages.finish()
        if (failed == null) {
            onDismiss()
        } else {
            failedPage = failed
            selectedId = failed.libraryId
            closing = false
        }
    }
    fun close() {
        if (closing) return
        // The rejected edit has been rolled back. A second Back acknowledges the error.
        failedPage?.dismissSaveError()
        failedPage = null
        closing = true
    }

    Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val homeFocus = remember { FocusRequester() }
        var hasFocus by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = homeFocus::requestFocus,
                isFocused = { hasFocus },
            )
        }
        Column(
            Modifier.fillMaxSize().background(SettingsBackground).padding(horizontal = 48.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 824.dp).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    text = stringResource(CommonR.string.settings_homeSections_title),
                    style = MaterialTheme.typography.displaySmall.copy(fontSize = 24.sp, lineHeight = 28.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    val home = stringResource(CommonR.string.tab_home)
                    LazyColumn(
                        Modifier.width(218.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                    ) {
                        item(key = "home") {
                            SectionPageButton(home, selected == null,
                                Modifier.focusRequester(homeFocus).onFocusChanged { hasFocus = it.isFocused },
                            ) { if (!closing) selectedId = null }
                        }
                        items(libraries, key = { it.id }) { library ->
                            SectionPageButton(library.name, selected == library) {
                                if (!closing) selectedId = library.id
                            }
                        }
                        if (result.failed) {
                            item {
                                Text(stringResource(CommonR.string.library_error_loadLibraries), color = MaterialTheme.colorScheme.error)
                                HomeSectionsControlButton(label = stringResource(CommonR.string.common_retry), onClick = { refresh++ })
                            }
                        }
                    }
                    // One child of this row, or an open options menu would push the panel aside.
                    Box(Modifier.fillMaxSize()) {
                        key(editor) {
                            SectionPanel(
                                editor, selected?.name ?: home, selected?.let(::listOf) ?: libraries,
                                closing, failedPage?.let { it != editor } == true, ::close,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun SectionPageButton(label: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().semantics { selected = active },
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = if (active) 0.18f else 0.05f),
            contentColor = Color.White,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
        ),
        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(8.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, Modifier.weight(1f), fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
            if (active) Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun SectionPanel(
    editor: SectionPageEditor,
    pageTitle: String,
    /** The libraries whose collections this page can show. */
    libraries: List<UserLibrary>,
    closing: Boolean,
    otherPageFailed: Boolean,
    close: () -> Unit,
) {
    val isHome = editor.libraryId == null
    val state by editor.state.collectAsState()
    val rows = state.rows.filterNot { it.id in state.excludedIds }
    // Keyed by the set of rows, not their order, so a move keeps the
    // requesters the focus restoration below is aiming at.
    val rowFocusRequesters = remember(rows.map { it.id }.sorted()) {
        rows.associate { row ->
            row.id to HomeSectionRowFocusRequesters(
                moveUp = FocusRequester(),
                moveDown = FocusRequester(),
                options = FocusRequester(),
            )
        }
    }
    var focusedMoveControl by remember { mutableStateOf<Pair<String, Int>?>(null) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val doneFocus = remember { FocusRequester() }
    var doneFocused by remember { mutableStateOf(false) }
    /** For when the control that had focus is gone or switched off. */
    fun focusDone() {
        scope.launch {
            requestFocusUntilObserved(
                maxAttempts = TvFrameRelocationMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = doneFocus::requestFocus,
                isFocused = { doneFocused },
            )
        }
    }
    var addingRow by remember { mutableStateOf(false) }
    var confirmingReset by remember { mutableStateOf(false) }
    var optionsFor by remember { mutableStateOf<String?>(null) }
    /** The row whose options button takes focus once the list shows the change made there. */
    var focusOptionsOf by remember { mutableStateOf<String?>(null) }
    val headerItems = (if (state.separateNextUp != null) 1 else 0) + state.switches.size
    LaunchedEffect(focusOptionsOf, rowFocusRequesters) {
        val id = focusOptionsOf ?: return@LaunchedEffect
        val requester = rowFocusRequesters[id]?.options ?: return@LaunchedEffect
        listState.scrollToItem(headerItems + rows.indexOfFirst { it.id == id })
        requestFocusUntilObserved(
            maxAttempts = TvFrameRelocationMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = requester::requestFocus,
            isFocused = { focusedMoveControl == (id to OPTIONS_CONTROL) },
        )
        focusOptionsOf = null
    }
    fun moveToEnd(row: ProfileSectionSetting, top: Boolean) {
        val index = rows.indexOfFirst { it.id == row.id }
        editor.move(row.id, if (top) -index else rows.lastIndex - index)
        focusOptionsOf = row.id
    }
    fun delete(row: ProfileSectionSetting) {
        val index = rows.indexOfFirst { it.id == row.id }
        val neighbour = rows.getOrNull(index + 1) ?: rows.getOrNull(index - 1)
        editor.deleteRow(row.id)
        if (neighbour != null) focusOptionsOf = neighbour.id else focusDone()
    }
    var isEditing by remember { mutableStateOf(false) }
    fun move(row: ProfileSectionSetting, offset: Int) {
        val index = rows.indexOfFirst { it.id == row.id }
        val target = index + offset
        if (closing || index < 0 || target !in rows.indices) return
        val lastIndex = rows.lastIndex
        // Home's other settings sit above the rows in the same list, so ask it where the row is.
        val listIndex = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == row.id }?.index
        editor.move(row.id, offset)
        if (listIndex != null) listState.keepMovedRowInView(listIndex + offset)

        scope.launch {
            val requesters = rowFocusRequesters[row.id] ?: return@launch
            val (requester, direction) = when (target) {
                0 -> requesters.moveDown to 1
                lastIndex -> requesters.moveUp to -1
                else -> if (offset < 0) requesters.moveUp to -1 else requesters.moveDown to 1
            }
            requestFocusUntilObserved(
                maxAttempts = TvFrameRelocationMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = requester::requestFocus,
                isFocused = { focusedMoveControl == (row.id to direction) },
            )
        }
    }

    val canEdit = !closing && !state.isLoading && !state.isResetting && state.loadError == null
    val optionsIndex = rows.indexOfFirst { it.id == optionsFor }
    val optionsRowGone = optionsFor != null && optionsIndex < 0
    LaunchedEffect(optionsRowGone) {
        if (!optionsRowGone) return@LaunchedEffect
        optionsFor = null
        focusDone()
    }
    rows.getOrNull(optionsIndex)?.let { row ->
        fun choice(key: String, title: String, icon: ImageVector, enabled: Boolean, act: () -> Unit) =
            TvDialogOption(key, title, enabled = enabled && canEdit, icon = icon) {
                optionsFor = null
                act()
            }
        TvOptionDialog(
            title = sectionTitle(row),
            options = listOfNotNull(
                choice("top", stringResource(CommonR.string.home_customize_moveToTop), Icons.Filled.VerticalAlignTop, optionsIndex > 0) {
                    moveToEnd(row, top = true)
                },
                choice("bottom", stringResource(CommonR.string.home_customize_moveToBottom), Icons.Filled.VerticalAlignBottom, optionsIndex < rows.lastIndex) {
                    moveToEnd(row, top = false)
                },
                choice("delete", stringResource(CommonR.string.home_customize_deleteRow), Icons.Filled.Delete, enabled = true) { delete(row) }
                    .takeIf { row.isCustom },
            ),
            onDismiss = { optionsFor = null },
        )
    }
    if (addingRow) {
        TvAddRowPicker(
            pageName = pageTitle,
            rows = state.rows,
            libraries = libraries,
            error = state.saveError,
            // The rows as they are now: a second press can come before the check mark is drawn.
            onAdd = { row -> if (canEdit && editor.state.value.rows.none { !it.hidden && row.matches(it) }) editor.addRow(row) },
            onDismiss = { addingRow = false },
        )
    }
    if (confirmingReset) {
        TvSettingsConfirmDialog(
            title = stringResource(CommonR.string.home_customize_resetConfirmTitle),
            message = stringResource(CommonR.string.home_customize_resetConfirmBody),
            confirmLabel = stringResource(CommonR.string.home_customize_resetConfirmAction),
            onConfirm = {
                confirmingReset = false
                editor.resetToServerDefault()
                // Reset is switched off until the page has loaded again.
                focusDone()
            },
            onDismiss = { confirmingReset = false },
        )
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HomeSectionsCard {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(pageTitle, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        stringResource(when {
                            !isHome -> CommonR.string.library_recommended
                            isEditing -> CommonR.string.settings_homeSections_editingHint
                            else -> CommonR.string.settings_homeSections_hint
                        }),
                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 17.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HomeSectionsControlButton(
                    label = stringResource(CommonR.string.home_customize_addRow),
                    onClick = { addingRow = true },
                    enabled = canEdit,
                )
                HomeSectionsControlButton(
                    label = stringResource(if (isEditing) CommonR.string.settings_homeSections_doneEditing else CommonR.string.settings_homeSections_edit),
                    onClick = { isEditing = !isEditing },
                    enabled = rows.size >= 2,
                )
                HomeSectionsControlButton(
                    label = stringResource(CommonR.string.common_done),
                    onClick = close,
                    focusRequester = doneFocus,
                    onFocusChanged = { doneFocused = it },
                )
            }
        }
        when {
            rows.isEmpty() && state.isLoading -> HomeSectionsMessage(stringResource(CommonR.string.common_loading))
            rows.isEmpty() && state.loadError != null -> {
                HomeSectionsMessage(state.loadError!!.text())
                HomeSectionsControlButton(label = stringResource(CommonR.string.common_retry), onClick = { editor.load() })
            }
            rows.isEmpty() -> {
                HomeSectionsMessage(stringResource(
                    if (isHome) CommonR.string.settings_homeSections_empty else CommonR.string.library_noRecommendations
                ))
                ResetLayoutCard(canEdit) { confirmingReset = true }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    state.separateNextUp?.let { separate ->
                        item {
                            HomeSectionsCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(CommonR.string.settingsManifest_ui_next_up_mode_label),
                                        color = Color.White,
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp),
                                    )
                                    HomeSectionsControlButton(
                                        label = stringResource(
                                            if (separate) CommonR.string.settingsManifest_ui_next_up_mode_option_separate
                                            else CommonR.string.settingsManifest_ui_next_up_mode_option_combined,
                                        ),
                                        onClick = { if (!closing) editor.toggleNextUp() },
                                    )
                                }
                            }
                        }
                    }
                    items(state.switches.entries.toList(), key = { it.key }) { (switch, on) ->
                        HomeSwitchRow(switch, on, onToggle = { if (!closing) editor.setSwitch(switch, !on) })
                    }
                    items(rows, key = { it.id }) { section ->
                        val visible = !section.hidden
                        val index = rows.indexOfFirst { it.id == section.id }
                        HomeSectionEditorRow(
                            section = section,
                            isHome = isHome,
                            visible = visible,
                            editing = isEditing,
                            canMoveUp = index > 0,
                            canMoveDown = index in 0 until rows.lastIndex,
                            focusRequesters = rowFocusRequesters.getValue(section.id),
                            onMoveFocusChanged = { direction, focused ->
                                val control = section.id to direction
                                when {
                                    focused -> focusedMoveControl = control
                                    focusedMoveControl == control -> focusedMoveControl = null
                                }
                            },
                            onMoveUp = { move(section, -1) },
                            onMoveDown = { move(section, 1) },
                            onToggleVisibility = {
                                if (!closing) editor.setHidden(section.id, hidden = visible)
                            },
                            onOptions = { optionsFor = section.id },
                        )
                    }
                    item { ResetLayoutCard(canEdit) { confirmingReset = true } }
                }
            }
        }
        val failure = state.saveError?.text() ?: if (otherPageFailed) stringResource(CommonR.string.settings_spoilers_saveFailedDetail) else null
        val footer = when {
            failure != null -> failure
            closing -> stringResource(CommonR.string.common_loading)
            isEditing -> stringResource(CommonR.string.settings_homeSections_moveFooter)
            isHome -> stringResource(CommonR.string.settings_homeSections_visibilityFooter)
            else -> null
        }
        if (footer != null) {
            Text(footer, style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = if (failure != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Keeps the row moved to [index] on screen. By default the list follows its
 * first visible row by key, which can push the moved row out of view, and a
 * row that isn't composed can't hold focus.
 */
private fun LazyListState.keepMovedRowInView(index: Int) {
    val first = firstVisibleItemIndex
    val lastWhole = layoutInfo.visibleItemsInfo.lastOrNull { it.offset + it.size <= layoutInfo.viewportEndOffset }?.index
    when {
        index <= first -> requestScrollToItem(index)
        lastWhole != null && index > lastWhole -> requestScrollToItem(first + 1, firstVisibleItemScrollOffset)
        else -> requestScrollToItem(first, firstVisibleItemScrollOffset)
    }
}

private data class HomeSectionRowFocusRequesters(
    val moveUp: FocusRequester,
    val moveDown: FocusRequester,
    val options: FocusRequester,
)

@Composable
private fun HomeSectionsCard(content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(7.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.White.copy(alpha = 0.07f), shape)
            .border(1.dp, Color.White.copy(alpha = 0.09f), shape),
    ) {
        content()
    }
}

@Composable
private fun HomeSwitchRow(switch: HomeSwitch, on: Boolean, onToggle: () -> Unit) {
    val label = stringResource(switch.label)
    val value = stringResource(if (on) CommonR.string.settings_on else CommonR.string.settings_off)
    HomeSectionsCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(label, color = Color.White, style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp))
                Text(
                    stringResource(switch.description),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HomeSectionsControlButton(label = value, contentDescription = "$label, $value", onClick = onToggle)
        }
    }
}

@Composable
private fun HomeSectionsMessage(message: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(100.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HomeSectionEditorRow(
    section: ProfileSectionSetting,
    isHome: Boolean,
    visible: Boolean,
    editing: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    focusRequesters: HomeSectionRowFocusRequesters,
    onMoveFocusChanged: (direction: Int, focused: Boolean) -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onToggleVisibility: () -> Unit,
    onOptions: () -> Unit,
) {
    val title = sectionTitle(section)
    HomeSectionsCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .alpha(if (visible) 1f else 0.42f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = title,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 14.sp,
                            lineHeight = 17.sp,
                        ),
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (section.isCustom) {
                        Text(
                            stringResource(CommonR.string.home_customize_badgeYours),
                            Modifier.background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(50)).padding(horizontal = 7.dp, vertical = 1.dp),
                            fontSize = 12.sp, lineHeight = 15.sp, color = Color.White,
                        )
                    }
                }
                if (!visible && isHome) {
                    Text(
                        text = stringResource(CommonR.string.home_editor_rowHidden),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (editing) {
                HomeSectionsControlButton(
                    icon = Icons.Filled.KeyboardArrowUp,
                    contentDescription = stringResourceWithNames(CommonR.string.settings_homeSections_moveEarlier, title),
                    onClick = onMoveUp,
                    enabled = canMoveUp,
                    compact = true,
                    focusRequester = focusRequesters.moveUp,
                    onFocusChanged = { onMoveFocusChanged(-1, it) },
                )
                HomeSectionsControlButton(
                    icon = Icons.Filled.KeyboardArrowDown,
                    contentDescription = stringResourceWithNames(CommonR.string.settings_homeSections_moveLater, title),
                    onClick = onMoveDown,
                    enabled = canMoveDown,
                    compact = true,
                    focusRequester = focusRequesters.moveDown,
                    onFocusChanged = { onMoveFocusChanged(1, it) },
                )
            }
            HomeSectionsControlButton(
                icon = if (visible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff,
                contentDescription = if (visible) {
                    stringResourceWithNames(CommonR.string.settings_homeSections_hide, title)
                } else {
                    stringResourceWithNames(CommonR.string.settings_homeSections_show, title)
                },
                onClick = onToggleVisibility,
                compact = true,
            )
            HomeSectionsControlButton(
                icon = Icons.Filled.MoreVert,
                contentDescription = "$title, ${stringResource(CommonR.string.detail_moreOptions)}",
                onClick = onOptions,
                compact = true,
                focusRequester = focusRequesters.options,
                onFocusChanged = { onMoveFocusChanged(OPTIONS_CONTROL, it) },
            )
        }
    }
}

/** Beside -1 and 1, the row's move buttons. */
private const val OPTIONS_CONTROL = 0

@Composable
private fun ResetLayoutCard(enabled: Boolean, onReset: () -> Unit) {
    HomeSectionsCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(CommonR.string.home_customize_resetFooter),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // On the right, or Left from the last rows would stop here before the list of pages.
            HomeSectionsControlButton(label = stringResource(CommonR.string.home_customize_resetToDefault), onClick = onReset, enabled = enabled)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun HomeSectionsControlButton(
    onClick: () -> Unit,
    label: String? = null,
    icon: ImageVector? = null,
    contentDescription: String? = null,
    enabled: Boolean = true,
    compact: Boolean = false,
    focusRequester: FocusRequester? = null,
    onFocusChanged: ((Boolean) -> Unit)? = null,
) {
    val shape = RoundedCornerShape(6.dp)
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.09f),
            contentColor = Color.White,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
            pressedContainerColor = FocusedContainer,
            pressedContentColor = FocusedContent,
            disabledContainerColor = Color.White.copy(alpha = 0.04f),
            disabledContentColor = Color.White.copy(alpha = 0.28f),
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)), shape = shape),
            focusedBorder = Border.None,
            pressedBorder = Border.None,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
        modifier = (focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .focusProperties { canFocus = enabled }
            .then(onFocusChanged?.let { callback ->
                Modifier.onFocusChanged { callback(it.isFocused) }
            } ?: Modifier)
            .then(
                if (compact) {
                    Modifier.size(38.dp)
                } else {
                    // A label control is wrap-content horizontally. Its child
                    // must not use fillMaxSize(): this button sits in a Row
                    // whose main axis is intentionally unbounded while its
                    // children are measured, so fillMaxSize made the first
                    // "Edit" control consume the entire editor panel and
                    // pushed Done + every section row off-screen.
                    Modifier
                        .height(38.dp)
                        .widthIn(min = 68.dp)
                }
            ),
    ) {
        if (compact) {
            // A fixed square needs a fixed centering box. A wrap-content Row
            // only centred inside its own measured width, which left the eye
            // and reorder arrows visibly offset within the 38dp surface.
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                icon?.let {
                    Icon(
                        imageVector = it,
                        contentDescription = contentDescription,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    // Mirror the Surface's minimum width inside its content.
                    // Surface does not centre a wrap-content child when its
                    // own width is enlarged by widthIn(), so Edit/Done were
                    // left-biased inside their focus boxes.
                    .widthIn(min = 68.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = contentDescription,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (label != null) {
                    Text(
                        text = label,
                        modifier = Modifier.semantics { contentDescription?.let { this.contentDescription = it } },
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.sp,
                            lineHeight = 17.sp,
                        ),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

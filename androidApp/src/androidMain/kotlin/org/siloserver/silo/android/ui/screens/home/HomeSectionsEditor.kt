package org.siloserver.silo.android.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.filled.ViewCarousel
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import org.koin.compose.viewmodel.koinViewModel
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.screens.libraries.libraryIcon
import org.siloserver.silo.android.ui.screens.settings.SettingsDestructiveRow
import org.siloserver.silo.android.ui.screens.settings.SettingsSection
import org.siloserver.silo.android.ui.screens.settings.SettingsSectionCard
import org.siloserver.silo.android.ui.screens.settings.SettingsSegmentedRow
import org.siloserver.silo.android.ui.screens.settings.SettingsSwitchRow
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.pluralStringResourceWithNames
import org.siloserver.silo.common.i18n.sectionTitle
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.rememberViewerAccessKey
import org.siloserver.silo.common.ui.settings.description
import org.siloserver.silo.common.ui.settings.label
import org.siloserver.silo.common.ui.settings.rememberSectionLibraries
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.viewmodel.HomeSectionsEditorViewModel
import org.siloserver.silo.viewmodel.HomeSwitch

/** One editor per profile page, opened on [libraryId]'s or on Home. The server saves changes as they are made. */
@Composable
fun HomeSectionsEditor(
    onDismiss: () -> Unit,
    activeProfile: Profile?,
    libraryId: Int? = null,
    viewModel: HomeSectionsEditorViewModel = koinViewModel(),
) {
    val identities: IdentityTransitionBarrier = koinInject()
    val generation by identities.generation.collectAsState()
    val access = rememberViewerAccessKey(koinInject())
    key(viewModel, activeProfile?.id, generation, access) {
        SectionPagesDialog(onDismiss, activeProfile, libraryId, viewModel, generation)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SectionPagesDialog(
    onDismiss: () -> Unit,
    activeProfile: Profile?,
    initialLibraryId: Int?,
    viewModel: HomeSectionsEditorViewModel,
    generation: Long,
) {
    val pages = remember { viewModel.pages(activeProfile?.id, generation) }
    DisposableEffect(pages) { onDispose { pages.cancelReads() } }
    val settings: PlayerSettingsStore = koinInject()
    val showAudiobooks by settings.showAudiobooksFlow.collectAsState(initial = false)
    var refresh by remember { mutableIntStateOf(0) }
    val (libraries, libraryError, librariesLoaded) = rememberSectionLibraries(showAudiobooks, refresh, koinInject())
    var selectedId by remember { mutableStateOf(initialLibraryId) }
    LaunchedEffect(libraries, librariesLoaded) {
        if (librariesLoaded && libraries.none { it.id == selectedId }) selectedId = null
    }

    val editor = remember(selectedId) { pages.page(selectedId) }
    LaunchedEffect(editor) { editor.loadIfNeeded() }
    val state by key(editor) { editor.state.collectAsState() }
    val rows = remember(editor) { mutableStateListOf<ProfileSectionSetting>().apply { addAll(state.rows) } }
    var draggingId by remember(editor) { mutableStateOf<String?>(null) }
    LaunchedEffect(editor, state.rows, draggingId) {
        if (draggingId == null) {
            rows.clear()
            rows.addAll(state.rows)
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val saveError = state.saveError?.text()
    LaunchedEffect(editor, saveError) {
        val message = saveError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        editor.dismissSaveError()
    }

    val librarySaveFailed = stringResource(CommonR.string.settings_spoilers_saveFailedDetail)
    var closeAfterSave by remember { mutableStateOf(false) }
    LaunchedEffect(closeAfterSave) {
        if (!closeAfterSave) return@LaunchedEffect
        val failed = pages.finish()
        if (failed == null) {
            onDismiss()
        } else {
            closeAfterSave = false
            if (failed.libraryId == null || libraries.any { it.id == failed.libraryId }) {
                selectedId = failed.libraryId
            } else {
                failed.dismissSaveError()
                snackbarHostState.showSnackbar(librarySaveFailed)
            }
        }
    }

    fun close() {
        if (draggingId == null) closeAfterSave = true
    }
    val canEdit = !state.isLoading && !state.isResetting && !closeAfterSave
    var addingRow by remember(editor) { mutableStateOf(false) }
    /** The row just added, which the list scrolls to. */
    var addedId by remember(editor) { mutableStateOf<String?>(null) }

    if (addingRow) {
        val library = libraries.find { it.id == selectedId }
        AddRowDialog(
            page = AddRowPage(
                name = library?.name ?: stringResource(CommonR.string.tab_home),
                isHome = selectedId == null,
                rows = state.rows,
                libraries = libraries,
            ),
            collectionLibraries = if (library == null) libraries else listOf(library),
            onAdd = {
                addedId = editor.addRow(it)
                addingRow = false
            },
            onDismiss = { addingRow = false },
        )
    }

    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize().theatreGlassCanvas(),
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            floatingActionButton = {
                if (!state.isLoading && state.loadError == null) {
                    val label = stringResource(CommonR.string.home_customize_addRow)
                    ExtendedFloatingActionButton(
                        text = { Text(label) },
                        // The button hides its text from TalkBack.
                        icon = { Icon(Icons.Default.Add, contentDescription = label) },
                        onClick = { if (canEdit) addingRow = true },
                        containerColor = TheatreGlassColors.PrimaryText,
                        contentColor = TheatreGlassColors.Canvas,
                    )
                }
            },
            topBar = {
                SiloTopBar(
                    title = stringResource(CommonR.string.home_editor_title),
                    onBackClick = ::close,
                    containerColor = Color.Transparent,
                    centerTitle = true,
                    actions = {
                        if (state.pendingSaves > 0 || closeAfterSave) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                        TextButton(onClick = ::close, enabled = !closeAfterSave && draggingId == null) { Text(stringResource(CommonR.string.common_done)) }
                    },
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding), horizontalAlignment = Alignment.CenterHorizontally) {
                if (libraries.isNotEmpty()) {
                    SectionPageSwitcher(libraries, selectedId, !closeAfterSave && draggingId == null) { selectedId = it }
                }
                if (libraryError) {
                    Row(Modifier.widthIn(max = 680.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(CommonR.string.library_error_loadLibraries), Modifier.weight(1f))
                        TextButton(onClick = { refresh++ }) { Text(stringResource(CommonR.string.common_retry)) }
                    }
                }
                key(editor) {
                    PullToRefreshBox(
                        isRefreshing = state.isLoading && rows.isNotEmpty(),
                        onRefresh = {
                            if (!closeAfterSave && state.pendingSaves == 0 && draggingId == null) {
                                refresh++
                                editor.load(keepRows = true)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        when {
                            state.isLoading && rows.isEmpty() -> Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) { CircularProgressIndicator() }
                            state.loadError != null && rows.isEmpty() -> ErrorView(
                                message = state.loadError?.text() ?: stringResource(CommonR.string.home_editor_loadFailed),
                                onRetry = { editor.load() },
                            )
                            // Every row can have been removed from the page on the web.
                            rows.isEmpty() -> Column(Modifier.widthIn(max = 680.dp).padding(16.dp)) {
                                EmptyStateView(
                                    title = stringResource(CommonR.string.home_customize_emptyNoRowsTitle),
                                    subtitle = stringResource(CommonR.string.home_customize_emptyNoRowsBody),
                                    modifier = Modifier.weight(1f),
                                )
                                ResetLayoutSection(canEdit, editor::resetToServerDefault, Modifier.padding(bottom = AddRowClearance))
                            }
                            else -> HomeSectionReorderList(
                                rows = rows,
                                isHome = selectedId == null,
                                libraryName = libraries.find { it.id == selectedId }?.name,
                                separateNextUp = state.separateNextUp,
                                onToggleNextUp = editor::toggleNextUp,
                                switches = state.switches,
                                onSetSwitch = editor::setSwitch,
                                previews = state.previews,
                                enabled = canEdit,
                                saving = state.pendingSaves > 0,
                                draggingId = draggingId,
                                onDraggingIdChange = { draggingId = it },
                                onReorder = editor::setOrder,
                                onToggleHidden = { row -> editor.setHidden(row.id, !row.hidden) },
                                onDelete = { row -> editor.deleteRow(row.id) },
                                onReset = editor::resetToServerDefault,
                                addedId = addedId,
                                onAddedShown = { addedId = null },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Room below the last row for the Add Row button that floats over it. */
private val AddRowClearance = 88.dp

@Composable
private fun SectionPageSwitcher(
    libraries: List<UserLibrary>,
    selectedId: Int?,
    enabled: Boolean,
    onSelect: (Int?) -> Unit,
) {
    val list = rememberLazyListState()
    LaunchedEffect(selectedId, libraries) {
        val index = libraries.indexOfFirst { it.id == selectedId } + 1
        val layout = list.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
        if (item == null || item.offset < 0 || item.offset + item.size > layout.viewportEndOffset) {
            list.animateScrollToItem(index)
        }
    }
    LazyRow(
        state = list,
        modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
    ) {
        items(libraries.size + 1, key = { if (it == 0) 0 else libraries[it - 1].id }) { index ->
            val library = libraries.getOrNull(index - 1)
            val selected = selectedId == library?.id
            val color = if (selected) TheatreGlassColors.Canvas else TheatreGlassColors.PrimaryText
            Row(
                Modifier.heightIn(min = 48.dp).clip(CircleShape)
                    .background(if (selected) TheatreGlassColors.PrimaryText else TheatreGlassColors.RailSelected)
                    .selectable(selected, enabled, Role.Tab) { onSelect(library?.id) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(library?.let { libraryIcon(it.type) } ?: Icons.Default.Home, null, Modifier.size(18.dp), tint = color)
                Text(library?.name ?: stringResource(CommonR.string.tab_home),
                    Modifier.widthIn(max = 220.dp), color = color, style = MaterialTheme.typography.labelLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun HomeSectionReorderList(
    rows: MutableList<ProfileSectionSetting>,
    isHome: Boolean,
    /** Null on Home, and until the list of libraries arrives. */
    libraryName: String?,
    separateNextUp: Boolean?,
    onToggleNextUp: () -> Unit,
    switches: Map<HomeSwitch, Boolean>,
    onSetSwitch: (HomeSwitch, Boolean) -> Unit,
    draggingId: String?,
    onDraggingIdChange: (String?) -> Unit,
    onReorder: (List<String>, List<String>) -> Unit,
    previews: Map<String, ResolvedSection>,
    enabled: Boolean,
    saving: Boolean,
    onToggleHidden: (ProfileSectionSetting) -> Unit,
    onDelete: (ProfileSectionSetting) -> Unit,
    onReset: () -> Unit,
    addedId: String?,
    onAddedShown: () -> Unit,
) {
    val listState = rememberLazyListState()
    // Track the finger in list coordinates. Re-centering on every crossed
    // row would turn each half-row of travel into a full move.
    var draggedCenter by remember { mutableFloatStateOf(0f) }
    val (hidden, shown) = rows.partition { it.hidden }
    var expanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(addedId, rows.toList()) {
        val index = shown.indexOfFirst { it.id == addedId }
        if (index < 0) return@LaunchedEffect
        // The text above the rows, then the Next Up choice and the switches where the page has them.
        val above = 1 + (if (separateNextUp != null) 1 else 0) + (if (switches.isNotEmpty()) 1 else 0)
        listState.animateScrollToItem(above + index)
        onAddedShown()
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.widthIn(max = 680.dp).fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        userScrollEnabled = draggingId == null,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(
                text = listOfNotNull(
                    if (isHome) null else listOfNotNull(libraryName, stringResource(CommonR.string.library_recommended)).joinToString(" · "),
                    stringResource(CommonR.string.home_customize_subtitle),
                ).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                color = TheatreGlassColors.SecondaryText,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
        if (separateNextUp != null) {
            item {
                SettingsSectionCard {
                    SettingsSegmentedRow(
                        label = stringResource(CommonR.string.settingsManifest_ui_next_up_mode_label),
                        options = listOf(
                            stringResource(CommonR.string.settingsManifest_ui_next_up_mode_option_combined),
                            stringResource(CommonR.string.settingsManifest_ui_next_up_mode_option_separate),
                        ),
                        selectedIndex = if (separateNextUp) 1 else 0,
                        onIndexSelected = { if ((it == 1) != separateNextUp) onToggleNextUp() },
                        enabled = enabled && !saving && draggingId == null,
                        showDivider = false,
                    )
                }
            }
        }
        if (switches.isNotEmpty()) {
            item {
                SettingsSectionCard {
                    switches.entries.forEachIndexed { index, (switch, on) ->
                        SettingsSwitchRow(
                            label = stringResource(switch.label),
                            description = stringResource(switch.description),
                            checked = on,
                            onCheckedChange = { onSetSwitch(switch, it) },
                            enabled = enabled && draggingId == null,
                            showDivider = index > 0,
                        )
                    }
                }
            }
        }
        if (shown.isEmpty() && hidden.isNotEmpty()) {
            item {
                EmptyStateView(
                    title = stringResource(CommonR.string.home_customize_emptyAllHiddenTitle),
                    subtitle = stringResource(CommonR.string.home_customize_emptyAllHiddenBody),
                )
            }
        }
        itemsIndexed(shown, key = { _, row -> row.id }) { index, section ->
            val isDragging = draggingId == section.id
            val title = sectionTitle(section)
            val moveUp = stringResourceWithNames(CommonR.string.settings_homeSections_moveEarlier, title)
            val moveDown = stringResourceWithNames(CommonR.string.settings_homeSections_moveLater, title)
            fun move(to: Int) {
                val next = rows.moveVisibleRow(index, to)
                onReorder(rows.map { it.id }, next.map { it.id })
            }
            val actions = rowActions(section, onToggleHidden, onDelete, canMoveUp = index > 0, canMoveDown = index < shown.lastIndex) { toTop ->
                move(if (toTop) 0 else shown.lastIndex)
            }
            SettingsSectionCard(
                modifier = Modifier
                    .zIndex(if (isDragging) 1f else 0f)
                    .graphicsLayer {
                        val row = if (isDragging) listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == section.id } else null
                        translationY = if (row == null) 0f else draggedCenter - row.offset - row.size / 2f
                    }
                    .semantics {
                        if (enabled && draggingId == null) {
                            customActions = buildList {
                                if (index > 0) add(CustomAccessibilityAction(moveUp) { move(index - 1); true })
                                if (index < shown.lastIndex) add(CustomAccessibilityAction(moveDown) { move(index + 1); true })
                                actions.mapTo(this) { it.forTalkBack() }
                            }
                        }
                    },
            ) {
                Row(
                    modifier = Modifier.background(if (isDragging) TheatreGlassColors.RailSelected else Color.Transparent),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HomeRowSummary(section, previews[section.id], enabled && draggingId == null, onToggleHidden, actions)
                    if (shown.size > 1 && enabled) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .pointerInput(section.id, rows.size) {
                                    var startOrder = emptyList<String>()
                                    detectDragGestures(
                                        onDragStart = {
                                            startOrder = rows.map { it.id }
                                            val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == section.id } ?: return@detectDragGestures
                                            draggedCenter = row.offset + row.size / 2f
                                            onDraggingIdChange(section.id)
                                        },
                                        // A cancelled drag still keeps the moves it
                                        // made, so it saves like a finished one.
                                        onDragCancel = {
                                            onReorder(startOrder, rows.map { it.id })
                                            onDraggingIdChange(null)
                                        },
                                        onDragEnd = {
                                            onReorder(startOrder, rows.map { it.id })
                                            onDraggingIdChange(null)
                                        },
                                        onDrag = { change, amount ->
                                            change.consume()
                                            draggedCenter += amount.y
                                            val targetInfo = listState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
                                                info.key is String && draggedCenter.toInt() in info.offset..(info.offset + info.size)
                                            } ?: return@detectDragGestures
                                            val targetId = targetInfo.key as? String ?: return@detectDragGestures
                                            if (targetId == section.id) return@detectDragGestures
                                            val visible = rows.filterNot { it.hidden }
                                            val from = visible.indexOfFirst { it.id == section.id }
                                            val to = visible.indexOfFirst { it.id == targetId }
                                            if (from >= 0 && to >= 0) {
                                                val moved = rows.moveVisibleRow(from, to)
                                                moved.forEachIndexed { i, row -> rows[i] = row }
                                            }
                                        },
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Filled.DragHandle,
                                contentDescription = stringResourceWithNames(CommonR.string.home_editor_reorder, title),
                            )
                        }
                    }
                }
            }
        }
        if (hidden.isNotEmpty()) {
            val showHidden = expanded || shown.isEmpty()
            item {
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = shown.isNotEmpty()) { expanded = !expanded }
                        .heightIn(min = 48.dp).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!isHome) {
                        Icon(Icons.Filled.VisibilityOff, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    val label = when {
                        isHome -> CommonR.string.home_editor_rowHidden
                        shown.isEmpty() -> CommonR.string.library_page_a11ySections
                        showHidden -> CommonR.string.player_hud_technicalDetailsHide
                        else -> CommonR.string.player_hud_technicalDetailsShow
                    }
                    Text(stringResource(label), Modifier.weight(1f))
                    Text(hidden.size.toString(), color = TheatreGlassColors.SecondaryText)
                    if (shown.isNotEmpty()) {
                        Icon(
                            if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            stringResource(if (expanded) CommonR.string.downloads_entry_collapse else CommonR.string.downloads_entry_expand),
                        )
                    }
                }
            }
            if (showHidden) {
                items(hidden, key = { it.id }) { section ->
                    val actions = rowActions(section, onToggleHidden, onDelete)
                    SettingsSectionCard(
                        Modifier.semantics {
                            if (enabled && draggingId == null) customActions = actions.map { it.forTalkBack() }
                        },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            HomeRowSummary(section, previews[section.id], enabled && draggingId == null, onToggleHidden, actions)
                        }
                    }
                }
            }
        }
        item {
            ResetLayoutSection(enabled && draggingId == null, onReset, Modifier.padding(top = 12.dp, bottom = AddRowClearance))
        }
    }
}

@Composable
private fun ResetLayoutSection(enabled: Boolean, onReset: () -> Unit, modifier: Modifier = Modifier) {
    var confirming by remember { mutableStateOf(false) }
    SettingsSection(
        title = null,
        modifier = modifier,
        footer = stringResource(CommonR.string.home_customize_resetFooter),
    ) {
        SettingsDestructiveRow(
            label = stringResource(CommonR.string.home_customize_resetToDefault),
            onClick = { confirming = true },
            enabled = enabled,
        )
    }
    if (confirming) {
        SiloConfirmDialog(
            title = stringResource(CommonR.string.home_customize_resetConfirmTitle),
            body = stringResource(CommonR.string.home_customize_resetConfirmBody),
            confirmLabel = stringResource(CommonR.string.home_customize_resetConfirmAction),
            onConfirm = {
                confirming = false
                onReset()
            },
            onDismiss = { confirming = false },
        )
    }
}

// Server positions include hidden rows. A drag changes only the visible slots.
internal fun List<ProfileSectionSetting>.moveVisibleRow(from: Int, to: Int): List<ProfileSectionSetting> {
    val visible = filterNot { it.hidden }.toMutableList()
    if (from !in visible.indices || to !in visible.indices || from == to) return this
    visible.add(to, visible.removeAt(from))
    val reordered = visible.iterator()
    return map { if (it.hidden) it else reordered.next() }
}

private class RowAction(val label: String, val icon: ImageVector, val destructive: Boolean = false, val onClick: () -> Unit) {
    fun forTalkBack() = CustomAccessibilityAction(label) { onClick(); true }
}

/** What holding a row offers. Only a row the profile added can be deleted. */
@Composable
private fun rowActions(
    section: ProfileSectionSetting,
    onToggleHidden: (ProfileSectionSetting) -> Unit,
    onDelete: (ProfileSectionSetting) -> Unit,
    canMoveUp: Boolean = false,
    canMoveDown: Boolean = false,
    onMoveToEnd: (top: Boolean) -> Unit = {},
): List<RowAction> = buildList {
    if (canMoveUp) {
        add(RowAction(stringResource(CommonR.string.home_customize_moveToTop), Icons.Default.VerticalAlignTop) { onMoveToEnd(true) })
    }
    if (canMoveDown) {
        add(RowAction(stringResource(CommonR.string.home_customize_moveToBottom), Icons.Default.VerticalAlignBottom) { onMoveToEnd(false) })
    }
    add(
        RowAction(
            stringResource(if (section.hidden) CommonR.string.home_customize_showRow else CommonR.string.home_customize_hideRow),
            if (section.hidden) Icons.Default.Visibility else Icons.Default.VisibilityOff,
        ) { onToggleHidden(section) },
    )
    if (section.isCustom) {
        add(RowAction(stringResource(CommonR.string.home_customize_deleteRow), Icons.Default.Delete, destructive = true) { onDelete(section) })
    }
}

@Composable
private fun RowScope.HomeRowSummary(
    section: ProfileSectionSetting,
    preview: ResolvedSection?,
    enabled: Boolean,
    toggle: (ProfileSectionSetting) -> Unit,
    actions: List<RowAction>,
) {
    val title = sectionTitle(section)
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    Row(
        Modifier.weight(1f).pointerInput(enabled) {
            if (enabled) detectTapGestures(onLongPress = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                menuOpen = true
            })
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(12.dp))
        HomeRowArtwork(section.sectionType, preview)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(if (section.isCustom) CommonR.string.home_customize_badgeYours else CommonR.string.account_server),
                    Modifier.background(TheatreGlassColors.CustomBadgeBackground, CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                    color = TheatreGlassColors.SecondaryText, style = MaterialTheme.typography.labelSmall,
                )
                preview?.totalCount?.takeIf { it > 0 }?.let { count ->
                    Text(pluralStringResourceWithNames(CommonR.plurals.collections_itemCount, count),
                        color = TheatreGlassColors.SecondaryText, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        SiloDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            actions.forEach { action ->
                SiloMenuItem(
                    label = action.label,
                    icon = action.icon,
                    destructive = action.destructive,
                    onClick = {
                        menuOpen = false
                        action.onClick()
                    },
                )
            }
        }
    }
    IconButton(onClick = { toggle(section) }, enabled = enabled) {
        Icon(
            if (section.hidden) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
            contentDescription = stringResourceWithNames(
                if (section.hidden) CommonR.string.home_editor_show else CommonR.string.home_editor_hide, title,
            ),
            modifier = Modifier.background(TheatreGlassColors.CustomBadgeBackground, CircleShape).padding(8.dp).size(18.dp),
        )
    }
}

@Composable
private fun HomeRowArtwork(type: String, preview: ResolvedSection?) {
    val posters = remember(preview) {
        // Use series posters for episodes so the editor never reveals a hidden still.
        val items = preview?.items.orEmpty().asSequence().mapNotNull { item ->
            if (item.type == "episode" || item.posterIsEpisodeStill == true) {
                item.seriesPosterUrl?.let { it to item.seriesPosterThumbhash }
            } else item.posterUrl?.let { it to item.posterThumbhash }
        }
        (items + preview?.collections.orEmpty().asSequence().mapNotNull { card -> card.posterUrl?.let { it to card.posterThumbhash } })
            .filter { it.first.isNotBlank() }.distinctBy { it.first }.take(3).toList()
    }
    Box(Modifier.size(66.dp, 44.dp).clip(RoundedCornerShape(8.dp)).background(TheatreGlassColors.GlassPressed),
        contentAlignment = Alignment.Center) {
        if (posters.isEmpty()) {
            val icon = when {
                "watching" in type -> Icons.Default.PlayCircle
                "listening" in type -> Icons.AutoMirrored.Filled.QueueMusic
                "trending" in type -> Icons.AutoMirrored.Filled.TrendingUp
                "recommend" in type -> Icons.Default.AutoAwesome
                "rated" in type -> Icons.Default.Star
                "movie" in type -> Icons.Default.Movie
                "tv" in type -> Icons.Default.Tv
                else -> Icons.Default.ViewCarousel
            }
            Icon(icon, null, tint = TheatreGlassColors.SecondaryText)
        } else {
            Row(Modifier.fillMaxSize()) {
                posters.forEach { (url, hash) ->
                    ThumbhashImage(
                        url = url,
                        thumbhash = hash,
                        contentDescription = null,
                        modifier = Modifier.weight(1f).fillMaxSize(),
                        decodeSizePx = 144,
                        defaultArtwork = DefaultArtworkKind.forItemType(preview?.items?.firstOrNull()?.type),
                    )
                }
            }
        }
    }
}

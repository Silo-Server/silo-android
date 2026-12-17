package org.siloserver.silo.android.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.ViewCarousel
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.android.ui.screens.settings.SettingsSectionCard
import org.siloserver.silo.android.ui.screens.settings.SettingsSegmentedRow
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.pluralStringResourceWithNames
import org.siloserver.silo.common.i18n.sectionTitle
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.profileAmbientAccentColor
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.viewmodel.HomeSectionsEditorViewModel

/**
 * Editor for the active profile's Home rows. The order and visibility live
 * on the server, so they apply to this profile on every device and show in
 * the admin's Home sections card; each change saves at once.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeSectionsEditor(
    onDismiss: () -> Unit,
    activeProfile: Profile?,
    viewModel: HomeSectionsEditorViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsState()
    // Re-read on every open: another device or the admin may have changed
    // the layout since this editor was last shown.
    LaunchedEffect(viewModel) { viewModel.load() }
    val rows = remember { mutableStateListOf<ProfileSectionSetting>() }
    var draggingId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.rows, draggingId) {
        if (draggingId == null) {
            rows.clear()
            rows.addAll(state.rows)
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val saveError = state.saveError?.text()
    LaunchedEffect(saveError) {
        val message = saveError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.dismissSaveError()
    }

    var closeAfterSave by remember { mutableStateOf(false) }
    LaunchedEffect(closeAfterSave, state.pendingSaves, state.saveError) {
        if (closeAfterSave && state.pendingSaves == 0) {
            closeAfterSave = false
            if (state.saveError == null) onDismiss()
        }
    }

    fun close() {
        if (viewModel.state.value.pendingSaves > 0) closeAfterSave = true else onDismiss()
    }

    Dialog(
        onDismissRequest = ::close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize().theatreGlassCanvas(profileAmbientAccentColor(activeProfile)),
            containerColor = Color.Transparent,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                SiloTopBar(
                    title = stringResource(CommonR.string.home_editor_title),
                    onBackClick = ::close,
                    containerColor = Color.Transparent,
                    centerTitle = true,
                    actions = {
                        if (state.pendingSaves > 0) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                        TextButton(onClick = ::close) { Text(stringResource(CommonR.string.common_done)) }
                    },
                )
            },
        ) { padding ->
            PullToRefreshBox(
                isRefreshing = state.isLoading && rows.isNotEmpty(),
                onRefresh = { if (state.pendingSaves == 0 && draggingId == null) viewModel.load(keepRows = true) },
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.TopCenter,
            ) {
                when {
                    state.isLoading && rows.isEmpty() -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator() }
                    state.loadError != null && rows.isEmpty() -> ErrorView(
                        message = state.loadError?.text() ?: stringResource(CommonR.string.home_editor_loadFailed),
                        onRetry = { viewModel.load() },
                    )
                    rows.isEmpty() -> EmptyStateView(
                        title = stringResource(CommonR.string.home_editor_empty),
                        subtitle = stringResource(CommonR.string.home_editor_emptyBody),
                    )
                    else -> HomeSectionReorderList(
                        rows = rows,
                        separateNextUp = state.separateNextUp,
                        onToggleNextUp = viewModel::toggleNextUp,
                        previews = state.previews,
                        enabled = !state.isLoading && !closeAfterSave,
                        saving = state.pendingSaves > 0,
                        draggingId = draggingId,
                        onDraggingIdChange = { draggingId = it },
                        onReorder = viewModel::setOrder,
                        onToggleHidden = { row -> viewModel.setHidden(row.id, !row.hidden) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeSectionReorderList(
    rows: MutableList<ProfileSectionSetting>,
    separateNextUp: Boolean?,
    onToggleNextUp: () -> Unit,
    draggingId: String?,
    onDraggingIdChange: (String?) -> Unit,
    onReorder: (List<String>, List<String>) -> Unit,
    previews: Map<String, ResolvedSection>,
    enabled: Boolean,
    saving: Boolean,
    onToggleHidden: (ProfileSectionSetting) -> Unit,
) {
    val listState = rememberLazyListState()
    // Track the finger in list coordinates. Re-centering on every crossed
    // row would turn each half-row of travel into a full move.
    var draggedCenter by remember { mutableFloatStateOf(0f) }
    val (hidden, shown) = rows.partition { it.hidden }
    var expanded by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        state = listState,
        modifier = Modifier.widthIn(max = 680.dp).fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        userScrollEnabled = draggingId == null,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(
                text = stringResource(CommonR.string.home_editor_profileInstructions),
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
        itemsIndexed(shown, key = { _, row -> row.id }) { index, section ->
            val isDragging = draggingId == section.id
            val title = sectionTitle(section)
            val moveUp = stringResourceWithNames(CommonR.string.settings_homeSections_moveEarlier, title)
            val moveDown = stringResourceWithNames(CommonR.string.settings_homeSections_moveLater, title)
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
                                fun move(to: Int): Boolean {
                                    val next = rows.moveVisibleRow(index, to)
                                    onReorder(rows.map { it.id }, next.map { it.id })
                                    return true
                                }
                                if (index > 0) add(CustomAccessibilityAction(moveUp) { move(index - 1) })
                                if (index < shown.lastIndex) add(CustomAccessibilityAction(moveDown) { move(index + 1) })
                            }
                        }
                    },
            ) {
                Row(
                    modifier = Modifier.background(if (isDragging) TheatreGlassColors.RailSelected else Color.Transparent),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HomeRowSummary(section, previews[section.id], enabled && draggingId == null, onToggleHidden)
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
                    Text(stringResource(CommonR.string.home_editor_rowHidden), Modifier.weight(1f))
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
                    SettingsSectionCard {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            HomeRowSummary(section, previews[section.id], enabled && draggingId == null, onToggleHidden)
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.size(24.dp)) }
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

@Composable
private fun RowScope.HomeRowSummary(
    section: ProfileSectionSetting,
    preview: ResolvedSection?,
    enabled: Boolean,
    toggle: (ProfileSectionSetting) -> Unit,
) {
    val title = sectionTitle(section)
    Spacer(Modifier.width(12.dp))
    HomeRowArtwork(section.sectionType, preview)
    Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(if (section.isCustom) CommonR.string.settings_playback_customBadge else CommonR.string.account_server),
                Modifier.background(TheatreGlassColors.CustomBadgeBackground, CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                color = TheatreGlassColors.SecondaryText, style = MaterialTheme.typography.labelSmall,
            )
            preview?.totalCount?.takeIf { it > 0 }?.let { count ->
                Text(pluralStringResourceWithNames(CommonR.plurals.collections_itemCount, count),
                    color = TheatreGlassColors.SecondaryText, style = MaterialTheme.typography.labelSmall)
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

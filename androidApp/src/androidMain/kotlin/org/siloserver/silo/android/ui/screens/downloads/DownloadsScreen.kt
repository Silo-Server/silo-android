package org.siloserver.silo.android.ui.screens.downloads

import org.siloserver.silo.android.ui.navigation.OnTabReselected
import org.siloserver.silo.android.ui.navigation.ReportBottomNavPageTop
import org.siloserver.silo.android.ui.components.ReportTabHeaderScrim
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.util.formatBytes
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.downloads.rememberLegacyPublicDownloadPermission
import org.siloserver.silo.android.ui.components.LoadingIndicator
import org.siloserver.silo.common.R as CommonR
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.model.download.DownloadStatus
import org.koin.compose.viewmodel.koinViewModel

/**
 * Downloads tab. Header card shows section counts + storage usage; the list
 * below splits into Active (queued / in-flight, with progress), Ready
 * (completed, sorted by added-at via the server's record order), and
 * Failed (collapsed by default in v1 — just shows the count for now).
 *
 * @param onItemClick Called when a download item is tapped — typically
 *                    routes to ItemDetail.
 * @param showTopBar  Whether to show the screen's own top bar (false when
 *                    used as tab content under the main BottomNavBar).
 * @param onBackClick Back navigation handler for standalone mode.
 */
@Composable
fun DownloadsScreen(
    onItemClick: (DownloadItem) -> Unit,
    onReadEbook: (String, Int?) -> Unit = { _, _ -> },
    showTopBar: Boolean = false,
    onBackClick: (() -> Unit)? = null,
    contentTopPadding: Dp = 0.dp,
    viewModel: DownloadsViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.followWatchState() }
    }

    // Multi-select delete (mirrors iOS's edit-mode selection). Selection unit
    // is a top-level entry — selecting a series selects all its episodes.
    var isSelecting by remember { mutableStateOf(false) }
    var selectedEntryIds by remember { mutableStateOf(emptySet<String>()) }
    var pendingDelete by remember { mutableStateOf<PendingDelete?>(null) }
    var isReviewingWatched by rememberSaveable { mutableStateOf(false) }
    val topLevelEntries = state.sections.flatMap { it.entries }
    val selectedEntries = topLevelEntries.filter { it.id in selectedEntryIds }
    val selectedBytes = selectedEntries.sumOf { it.totalBytesUsed }
    // Prune selections whose entries were deleted or refreshed away.
    LaunchedEffect(state.sections) {
        val ids = topLevelEntries.map { it.id }.toSet()
        if (!selectedEntryIds.all { it in ids }) {
            selectedEntryIds = selectedEntryIds.filterTo(mutableSetOf()) { it in ids }
        }
    }

    fun exitSelectMode() {
        isSelecting = false
        selectedEntryIds = emptySet()
    }
    val context = LocalContext.current
    val strings = LocalResources.current
    val withDownloadPermission = rememberLegacyPublicDownloadPermission()
    val coroutineScope = rememberCoroutineScope()

    // Surface delete/refresh failures — without this the error in uiState
    // was never rendered anywhere.
    LaunchedEffect(state.error) {
        val message = state.error ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message.resolve(context.resources))
        viewModel.clearError()
    }

    Scaffold(
        topBar = {
            if (showTopBar) {
                org.siloserver.silo.android.ui.components.SiloTopBar(
                    title = stringResource(CommonR.string.tab_downloads),
                    onBackClick = onBackClick,
                )
            }
        },
        snackbarHost = {
            SnackbarHost(snackbarHostState, Modifier.padding(bottom = LocalBottomChromeInset.current))
        },
        containerColor = MaterialTheme.colorScheme.background,
        // Embedded in the tab shell (showTopBar = false) the shared floating
        // header already accounts for the status bar via contentTopPadding;
        // letting Scaffold add its own status-bar inset doubles the top gap.
        contentWindowInsets = if (showTopBar) ScaffoldDefaults.contentWindowInsets else WindowInsets(0),
    ) { padding ->
        when {
            state.isLoading -> {
                LoadingIndicator(
                    modifier = Modifier.padding(
                        top = padding.calculateTopPadding() + contentTopPadding,
                    ),
                )
            }
            state.isEmpty && state.subscriptions.isEmpty() -> {
                val online = rememberOnlineState()
                DownloadsEmptyState(
                    isOnline = online,
                    modifier = Modifier.padding(
                        top = padding.calculateTopPadding() + contentTopPadding,
                    ),
                )
            }
            else -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                val listState = rememberLazyListState()
                ReportTabHeaderScrim(listState)
                ReportBottomNavPageTop(listState)
                OnTabReselected { listState.animateScrollToItem(0) }
                DeferImagePresentationWhileScrolling(listState) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = if (showTopBar) contentTopPadding + 20.dp else contentTopPadding,
                        bottom = 8.dp + LocalBottomChromeInset.current,
                    ),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item(contentType = "downloads-total") {
                        DownloadsTotalCard(
                            totalBytesUsed = state.totalBytesUsed,
                            mediaTypeCount = state.sections.count { it.mediaType != null },
                        )
                    }

                    item(contentType = "downloads-actions") {
                        DownloadsActionRow(
                            hasMonitoredDownloads = state.subscriptions.isNotEmpty(),
                            isRunningMonitoredDownloads = state.isRunningMonitoredDownloads,
                            onRunMonitoredDownloads = viewModel::runMonitoredDownloadsNow,
                        )
                    }

                    if (!state.keepWatchedDownloads && state.reclaimable.isNotEmpty()) {
                        item(contentType = "downloads-reclaim") {
                            ReclaimWatchedCard(
                                items = state.reclaimable,
                                enabled = !state.isReclaiming,
                                onReview = {
                                    isReviewingWatched = true
                                    viewModel.refreshReclaimable()
                                },
                            )
                        }
                    }

                    item(contentType = "downloads-monitored") {
                        MonitoredDownloadsCard(
                            subscriptions = state.subscriptions,
                            isRunning = state.isRunningMonitoredDownloads,
                            onRunNow = viewModel::runMonitoredDownloadsNow,
                        )
                    }

                    renderNeedsAttention(
                        items = state.needsAttention,
                        retryingIds = state.retryingIds,
                        onRetry = { item -> withDownloadPermission { viewModel.retryDownload(item) } },
                        onDelete = { item -> viewModel.removeDownload(item.id) },
                    )

                    if (state.sections.isNotEmpty()) {
                        item(contentType = "downloads-select-bar") {
                            DownloadsSelectBar(
                                isSelecting = isSelecting,
                                selectedCount = selectedEntryIds.size,
                                allSelected = topLevelEntries.isNotEmpty() &&
                                    selectedEntryIds.size == topLevelEntries.size,
                                onEnterSelect = { isSelecting = true },
                                onToggleSelectAll = {
                                    selectedEntryIds = if (selectedEntryIds.size == topLevelEntries.size) {
                                        emptySet()
                                    } else {
                                        topLevelEntries.map { it.id }.toSet()
                                    }
                                },
                                onDone = { exitSelectMode() },
                            )
                        }
                    }

                    state.sections.forEach { section ->
                        renderSection(
                            section = section,
                            onItemClick = onItemClick,
                            onReadEbook = { item -> onReadEbook(item.contentId, item.fileId) },
                            onOpenExternalDownload = { item ->
                                if (!openDownloadInExternalApp(context, item)) {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar(strings.getString(CommonR.string.reader_external_noApp))
                                    }
                                }
                            },
                            onDeleteSingle = { item ->
                                // A failed download has no saved file to lose, so it goes at once, as on iOS.
                                if (item.isFailed) viewModel.removeDownload(item.id)
                                else pendingDelete = PendingDelete(listOf(item))
                            },
                            onDeleteEntry = { entry -> pendingDelete = PendingDelete(entry.items()) },
                            onDeleteSection = { sec -> pendingDelete = PendingDelete(sec.entries.flatMap { it.items() }) },
                            bytesPerSecond = viewModel::bytesPerSecond,
                            selecting = isSelecting,
                            selectedIds = selectedEntryIds,
                            onToggleSelect = { entry ->
                                selectedEntryIds = if (entry.id in selectedEntryIds) {
                                    selectedEntryIds - entry.id
                                } else {
                                    selectedEntryIds + entry.id
                                }
                            },
                        )
                    }

                    if (isSelecting && selectedEntryIds.isNotEmpty()) {
                        // Keep the last rows reachable above the floating bar.
                        item(contentType = "downloads-bulk-spacer") {
                            Spacer(modifier = Modifier.height(72.dp))
                        }
                    }
                }
                }

                if (isSelecting && selectedEntryIds.isNotEmpty()) {
                    Button(
                        onClick = { pendingDelete = PendingDelete(selectedEntries.flatMap { it.items() }, endsSelection = true) },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(
                                start = 16.dp,
                                top = 16.dp,
                                end = 16.dp,
                                bottom = 16.dp + LocalBottomChromeInset.current,
                            ),
                    ) {
                        Text(stringResource(CommonR.string.downloads_bulk_deleteButton, LocaleFormat.integer(selectedEntryIds.size), formatBytes(selectedBytes)))
                    }
                }
            }
        }
    }

    pendingDelete?.let { pending ->
        DeleteDownloadsDialog(
            pending = pending,
            onConfirm = {
                // The list can change while the question is up: skip what has left it,
                // and keep a download that was still running then and has finished since.
                // One that failed meanwhile has moved to the downloads that need attention.
                val current = (state.sections.flatMap { it.entries }.flatMap { it.items() } + state.needsAttention)
                    .associateBy { it.id }
                val deletable = pending.items.filter { asked ->
                    val now = current[asked.id]
                    now != null && (asked.isComplete || !now.isComplete)
                }
                viewModel.removeDownloadIds(
                    ids = deletable.map { it.id },
                    unlessFinished = deletable.filter { it.status != DownloadStatus.Completed }.mapTo(mutableSetOf()) { it.id },
                )
                pendingDelete = null
                if (pending.endsSelection) exitSelectMode()
            },
            onDismiss = { pendingDelete = null },
        )
    }

    if (isReviewingWatched) {
        // Restored after the app was closed in the background: nothing has been asked yet.
        // Also when another profile became active under the open sheet: theirs hasn't been asked about.
        val unasked = state.reviewCheck == null
        LaunchedEffect(unasked) { if (unasked) viewModel.refreshReclaimable() }
        DownloadReclaimSheet(
            items = state.reclaimable,
            check = state.reviewCheck ?: ReviewCheck.Checking,
            confirmedIds = state.reviewConfirmedIds,
            onCheckAgain = viewModel::refreshReclaimable,
            onDelete = { ids ->
                isReviewingWatched = false
                viewModel.reclaimWatched(ids)
            },
            onDismiss = { isReviewingWatched = false },
        )
    }
}

/** A delete the user has asked for and not yet confirmed. */
private data class PendingDelete(
    /** The downloads as they were when the question opened. */
    val items: List<DownloadItem>,
    val endsSelection: Boolean = false,
)

/**
 * Asks before a delete that costs a saved file or a running transfer: fetching
 * it again is slow, and impossible offline.
 */
@Composable
private fun DeleteDownloadsDialog(
    pending: PendingDelete,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Stopping one running download loses what it has fetched, not a saved file.
    val running = pending.items.singleOrNull()?.takeIf { !it.isComplete && !it.isFailed }
    if (running != null) {
        val bytes = running.fileSizeBytes
        SiloConfirmDialog(
            title = if (bytes > 0) {
                stringResource(CommonR.string.downloads_cancelPrompt_discard, formatBytes(bytes, currentFormatLocale()))
            } else {
                stringResource(CommonR.string.detail_cancelDownload_title)
            },
            body = stringResource(CommonR.string.detail_cancelDownload_body),
            confirmLabel = stringResource(CommonR.string.detail_cancelDownload_discard),
            dismissLabel = stringResource(CommonR.string.detail_cancelDownload_keep),
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    } else {
        val count = pending.items.size
        SiloConfirmDialog(
            title = stringResource(CommonR.string.downloads_bulk_title),
            // English never prints the count, but Croatian and Ukrainian do: their
            // `one` form also covers 21, 31, ..., so the count goes in as an argument.
            body = pluralStringResource(CommonR.plurals.downloads_bulk_body, count, count),
            confirmLabel = pluralStringResource(CommonR.plurals.downloads_bulk_confirm, count, count, LocaleFormat.integer(count)),
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    }
}

/**
 * Compact card above the list — title + section count on the left,
 * total storage used on the right. Per-section size + per-row size are
 * shown inline (see SectionHeaderRow / AggregateRow), so the card just
 * summarises the whole device.
 */
@Composable
private fun DownloadsTotalCard(
    totalBytesUsed: Long,
    mediaTypeCount: Int,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(CommonR.string.tab_downloads),
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
            )
            if (mediaTypeCount > 0) {
                Text(
                    text = pluralStringResource(CommonR.plurals.downloads_total_mediaTypes, mediaTypeCount, mediaTypeCount),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                )
            }
        }
        Text(
            text = formatBytes(totalBytesUsed, currentFormatLocale()),
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
            fontSize = 14.sp,
        )
    }
}

/**
 * Select / Select All / Done controls above the sections — the phone
 * analogue of iOS's toolbar edit-mode buttons ("N Selected" nav title).
 */
@Composable
private fun DownloadsSelectBar(
    isSelecting: Boolean,
    selectedCount: Int,
    allSelected: Boolean,
    onEnterSelect: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onDone: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isSelecting) {
            TextButton(onClick = onToggleSelectAll) {
                Text(stringResource(if (allSelected) CommonR.string.downloads_select_clear else CommonR.string.downloads_select_all))
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = pluralStringResource(CommonR.plurals.downloads_select_count, selectedCount, selectedCount, LocaleFormat.integer(selectedCount)),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
            TextButton(onClick = onDone) { Text(stringResource(CommonR.string.common_done)) }
        } else {
            Spacer(modifier = Modifier.weight(1f))
            TextButton(onClick = onEnterSelect) { Text(stringResource(CommonR.string.downloads_select_start)) }
        }
    }
}

@Composable
private fun DownloadsActionRow(
    hasMonitoredDownloads: Boolean,
    isRunningMonitoredDownloads: Boolean,
    onRunMonitoredDownloads: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(
            onClick = onRunMonitoredDownloads,
            enabled = hasMonitoredDownloads && !isRunningMonitoredDownloads,
            modifier = Modifier.weight(1f),
        ) {
            Text(
                stringResource(
                    if (isRunningMonitoredDownloads) CommonR.string.downloads_monitored_checking else CommonR.string.downloads_monitored_checkAll,
                ),
            )
        }
    }
}

/** "Free up 5.2 GB / 3 watched", and Review to choose what goes. */
@Composable
private fun ReclaimWatchedCard(items: List<DownloadItem>, enabled: Boolean, onReview: () -> Unit) {
    val reviewHint = pluralStringResource(CommonR.plurals.downloads_reclaim_reviewHint, items.size, items.size, LocaleFormat.integer(items.size))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f))
            .clickable(enabled = enabled, onClickLabel = reviewHint, onClick = onReview)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(CommonR.string.downloads_reclaim_freeUp, formatBytes(items.sumOf { it.fileSizeBytes }, currentFormatLocale())),
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
            )
            Text(
                text = pluralStringResource(CommonR.plurals.downloads_seriesRow_watchedCount, items.size, items.size, LocaleFormat.integer(items.size)),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
        }
        TextButton(onClick = onReview, enabled = enabled) { Text(stringResource(CommonR.string.downloads_reclaim_review)) }
    }
}

@Composable
private fun MonitoredDownloadsCard(
    subscriptions: List<DownloadSubscriptionUiItem>,
    isRunning: Boolean,
    onRunNow: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(CommonR.string.downloads_monitored_title),
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                )
                Text(
                    text = if (subscriptions.isEmpty()) {
                        stringResource(CommonR.string.downloads_monitored_none)
                    } else {
                        pluralStringResource(CommonR.plurals.downloads_monitored_active, subscriptions.size, subscriptions.size)
                    },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp,
                )
            }
            TextButton(
                onClick = onRunNow,
                enabled = subscriptions.isNotEmpty() && !isRunning,
            ) {
                Text(
                    stringResource(
                        if (isRunning) CommonR.string.downloads_monitored_checking else CommonR.string.downloads_monitored_checkNow,
                    ),
                )
            }
        }

        subscriptions.take(3).forEach { subscription ->
            Column {
                Text(
                    text = subscription.title,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                Text(
                    text = subscription.lastError ?: subscription.subtitle,
                    color = if (subscription.lastError == null) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(label: String) {
    Text(
        text = label.uppercase(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
    )
}

/**
 * Empty-state for the Downloads tab. Switches copy + iconography based on
 * connectivity so the user knows whether the list is "you haven't downloaded
 * anything yet" (online) vs. "you're offline and nothing was cached here"
 * (offline — distinct because there might be plenty of stuff on the server).
 *
 * Visual: large circle-tinted icon, headline, supporting copy. Background
 * gradient matches the Home/Downloads header card surface (same dark tint).
 */
@Composable
private fun DownloadsEmptyState(
    isOnline: Boolean,
    modifier: Modifier = Modifier,
) {
    val icon: ImageVector
    val title: String
    val subtitle: String
    val accent: Color
    if (isOnline) {
        icon = Icons.Outlined.DownloadForOffline
        title = stringResource(CommonR.string.downloads_empty_title)
        subtitle = stringResource(CommonR.string.downloads_empty_body)
        accent = MaterialTheme.colorScheme.primary
    } else {
        icon = Icons.Outlined.CloudOff
        title = stringResource(CommonR.string.downloads_offline_title)
        subtitle = stringResource(CommonR.string.downloads_offline_body)
        accent = Color(0xFFFFB86B)  // warm amber for offline state
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Tinted circle behind the icon for visual weight.
        Box(
            modifier = Modifier
                .size(120.dp)
                .clip(CircleShape)
                .background(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accent.copy(alpha = 0.18f),
                            accent.copy(alpha = 0.04f),
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(56.dp),
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )

        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(0.85f),
        )
    }
}

/** Lightweight reachability snapshot — true when the device has a validated
 *  internet capability, false on airplane mode / no signal. */
private fun isOnline(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
    val net = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(net) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

/**
 * Reactive online-state for Compose. Initial value is the snapshot at first
 * composition; subsequent changes come from a NetworkCallback registered
 * against an INTERNET-capability request. Callback is unregistered on
 * disposal so it doesn't outlive the composition.
 */
@Composable
private fun rememberOnlineState(): Boolean {
    val context = LocalContext.current
    var online by remember { mutableStateOf(isOnline(context)) }
    DisposableEffect(Unit) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { online = true }
            override fun onLost(network: Network) { online = isOnline(context) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm?.registerNetworkCallback(request, callback)
        onDispose { cm?.unregisterNetworkCallback(callback) }
    }
    return online
}

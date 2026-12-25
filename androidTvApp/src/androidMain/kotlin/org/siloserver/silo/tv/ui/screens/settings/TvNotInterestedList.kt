package org.siloserver.silo.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.catalog.notInterestedCaption
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvFrameRelocationMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvProfileFocusTarget
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent
import org.siloserver.silo.viewmodel.NotInterestedListViewModel

/**
 * Settings → Not Interested on TV: a full-screen list of the profile's marked
 * titles, newest first. Selecting a row chooses Show in Recommendations; once
 * the server confirms it the row leaves and focus moves to the row that took
 * its place (or Done when none is left).
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvNotInterestedList(
    onDismiss: () -> Unit,
    viewModel: NotInterestedListViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val doneFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    var listHasFocus by remember { mutableStateOf(false) }
    var doneHasFocus by remember { mutableStateOf(false) }
    var focusedId by remember { mutableStateOf<String?>(null) }
    /** The row whose Show in Recommendations was chosen, until it leaves. */
    var restoredId by remember { mutableStateOf<String?>(null) }
    var previousIds by remember { mutableStateOf(emptyList<String>()) }
    val rowFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }

    // Focus left the restored row before the server confirmed it. The viewer has
    // moved on, so the row leaving later must not pull focus back.
    fun forgetRestoredRow() {
        if (state.items.any { it.contentId == restoredId }) restoredId = null
    }
    fun leaveRows() {
        forgetRestoredRow()
        focusedId = null
    }

    BackHandler(onBack = onDismiss)

    LaunchedEffect(Unit) {
        // The view model outlives the list (it belongs to Settings), so each
        // opening reads the marks again.
        viewModel.reloadIfSettled()
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = doneFocusRequester::requestFocus,
            isFocused = { listHasFocus },
        )
    }

    // A restored title leaves the list; the row that takes its place (or the
    // one before it, at the end) gets focus, and Done when the list empties.
    // The restored row is remembered from the click: by the time the list
    // changes, Compose has already moved focus off the removed row, to the
    // row above it.
    LaunchedEffect(state.items) {
        val ids = state.items.map { it.contentId }
        val before = previousIds
        previousIds = ids
        val gone = listOfNotNull(restoredId, focusedId).firstOrNull { it !in ids } ?: return@LaunchedEffect
        if (gone == restoredId) restoredId = null
        val nextId = tvProfileFocusTarget(before, ids, gone, hasMaterialized = true, initialIds = emptyList())
        // Compose already moved focus there, and asking again reports no change.
        if (nextId != null && focusedId == nextId) return@LaunchedEffect
        focusedId = null
        val requester = nextId?.let { rowFocusRequesters.getOrPut(it) { FocusRequester() } } ?: doneFocusRequester
        if (nextId != null) listState.scrollToItem(ids.indexOf(nextId))
        requestFocusUntilObserved(
            maxAttempts = TvFrameRelocationMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = requester::requestFocus,
            isFocused = { if (nextId == null) doneHasFocus else focusedId == nextId },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onFocusChanged { listHasFocus = it.hasFocus }
                .background(SettingsBackground),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .widthIn(max = 640.dp)
                    .padding(horizontal = 36.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(CommonR.string.settings_notInterested_title),
                            style = MaterialTheme.typography.displaySmall.copy(fontSize = 22.sp, lineHeight = 26.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                        )
                        Text(
                            text = stringResource(CommonR.string.settings_notInterested_description),
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HomeSectionsControlButton(
                        label = stringResource(CommonR.string.common_done),
                        onClick = onDismiss,
                        focusRequester = doneFocusRequester,
                        onFocusChanged = { focused ->
                            doneHasFocus = focused
                            if (focused) leaveRows()
                        },
                    )
                }

                when {
                    state.isLoading -> NotInterestedMessage(stringResource(CommonR.string.settings_notInterested_loading))
                    state.loadFailed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NotInterestedMessage(stringResource(CommonR.string.settings_notInterested_loadFailed))
                        HomeSectionsControlButton(
                            label = stringResource(CommonR.string.common_retry),
                            onClick = viewModel::retry,
                        )
                    }
                    state.isEmpty -> NotInterestedMessage(stringResource(CommonR.string.settings_notInterested_empty))
                    else -> LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(state.items, key = { _, item -> item.contentId }) { index, item ->
                            NotInterestedRow(
                                item = item,
                                restoring = item.contentId in state.restoring,
                                restoreFailed = item.contentId in state.restoreFailed,
                                focusRequester = remember(item.contentId) {
                                    rowFocusRequesters.getOrPut(item.contentId) { FocusRequester() }
                                },
                                onFocused = {
                                    if (item.contentId != restoredId) forgetRestoredRow()
                                    focusedId = item.contentId
                                    // Fetching the next page early keeps a long list moving under the remote.
                                    // After a failure, Retry asks.
                                    if (index >= state.items.size - 5 && !state.loadMoreFailed) viewModel.loadMore()
                                },
                                onClick = {
                                    restoredId = item.contentId
                                    viewModel.restore(item.contentId)
                                },
                            )
                        }
                        if (state.isLoadingMore) {
                            item(key = "loading-more") {
                                NotInterestedMessage(stringResource(CommonR.string.settings_notInterested_loading))
                            }
                        } else if (state.loadMoreFailed) {
                            item(key = "load-more-failed") {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(
                                        text = stringResource(CommonR.string.settings_notInterested_loadMoreFailed),
                                        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    HomeSectionsControlButton(
                                        label = stringResource(CommonR.string.common_retry),
                                        onClick = {
                                            // Loading removes this button. The last title is next to it,
                                            // and the new ones appear right below.
                                            state.items.lastOrNull()?.let { rowFocusRequesters[it.contentId]?.requestFocus() }
                                            viewModel.loadMore()
                                        },
                                        onFocusChanged = { if (it) leaveRows() },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun NotInterestedRow(
    item: BrowseItem,
    restoring: Boolean,
    restoreFailed: Boolean,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(7.dp)
    Surface(
        onClick = { if (!restoring) onClick() },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.07f),
            contentColor = Color.White,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
            pressedContainerColor = FocusedContainer,
            pressedContentColor = FocusedContent,
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, Color.White.copy(alpha = 0.09f)), shape = shape),
            focusedBorder = Border.None,
            pressedBorder = Border.None,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ThumbhashImage(
                url = item.posterUrl,
                thumbhash = item.posterThumbhash,
                contentDescription = null,
                defaultArtwork = DefaultArtworkKind.forItemType(item.type),
                modifier = Modifier
                    .width(36.dp)
                    .height(54.dp)
                    .clip(RoundedCornerShape(4.dp))
                    // Holds the poster's place while it loads.
                    .background(Color.White.copy(alpha = 0.07f)),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp, lineHeight = 18.sp),
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (restoreFailed) stringResource(CommonR.string.settings_notInterested_restoreFailed) else item.notInterestedCaption(),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                    color = if (focused) FocusedContent.copy(alpha = 0.7f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = stringResource(CommonR.string.settings_notInterested_restore),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp),
                modifier = Modifier.padding(start = 8.dp),
                color = (if (focused) FocusedContent else Color.White).copy(alpha = if (restoring) 0.4f else 1f),
            )
        }
    }
}

@Composable
private fun NotInterestedMessage(message: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(80.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

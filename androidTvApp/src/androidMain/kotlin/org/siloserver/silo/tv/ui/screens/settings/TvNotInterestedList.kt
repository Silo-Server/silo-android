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
import androidx.compose.runtime.mutableIntStateOf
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
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvFrameRelocationMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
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
    val retryFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    var listHasFocus by remember { mutableStateOf(false) }
    var focusedId by remember { mutableStateOf<String?>(null) }
    var focusedIndex by remember { mutableIntStateOf(-1) }
    val rowFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }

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
    LaunchedEffect(state.items) {
        val gone = focusedId ?: return@LaunchedEffect
        if (state.items.any { it.contentId == gone }) return@LaunchedEffect
        focusedId = null
        val next = state.items.getOrNull(focusedIndex.coerceAtMost(state.items.lastIndex))
        val requester = next?.let { rowFocusRequesters.getOrPut(it.contentId) { FocusRequester() } } ?: doneFocusRequester
        if (next != null) listState.scrollToItem(focusedIndex.coerceAtMost(state.items.lastIndex))
        requestFocusUntilObserved(
            maxAttempts = TvFrameRelocationMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = requester::requestFocus,
            isFocused = { next == null || focusedId == next.contentId },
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
                    NotInterestedButton(
                        label = stringResource(CommonR.string.common_done),
                        onClick = onDismiss,
                        focusRequester = doneFocusRequester,
                    )
                }

                when {
                    state.isLoading -> NotInterestedMessage(stringResource(CommonR.string.settings_notInterested_loading))
                    state.loadFailed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NotInterestedMessage(stringResource(CommonR.string.settings_notInterested_loadFailed))
                        NotInterestedButton(
                            label = stringResource(CommonR.string.common_retry),
                            onClick = viewModel::retry,
                            focusRequester = retryFocusRequester,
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
                                focusRequester = rowFocusRequesters.getOrPut(item.contentId) { FocusRequester() },
                                onFocused = {
                                    focusedId = item.contentId
                                    focusedIndex = index
                                    // Fetching the next page early keeps a long list moving under the remote.
                                    if (index >= state.items.size - 5) viewModel.loadMore()
                                },
                                onClick = { viewModel.restore(item.contentId) },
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
                                    NotInterestedButton(
                                        label = stringResource(CommonR.string.common_retry),
                                        onClick = viewModel::loadMore,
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
    val caption = listOfNotNull(
        item.year.takeIf { it > 0 }?.let { LocaleFormat.integer(it) },
        stringResource(if (item.type == "series") CommonR.string.settings_notInterested_series else CommonR.string.settings_notInterested_movie),
    ).joinToString(" · ")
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
                    .clip(RoundedCornerShape(4.dp)),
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
                    text = if (restoreFailed) stringResource(CommonR.string.settings_notInterested_restoreFailed) else caption,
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

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun NotInterestedButton(label: String, onClick: () -> Unit, focusRequester: FocusRequester? = null) {
    val shape = RoundedCornerShape(6.dp)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.09f),
            contentColor = Color.White,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
            pressedContainerColor = FocusedContainer,
            pressedContentColor = FocusedContent,
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)), shape = shape),
            focusedBorder = Border.None,
            pressedBorder = Border.None,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
        modifier = (focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier).height(38.dp).widthIn(min = 68.dp),
    ) {
        Box(modifier = Modifier.fillMaxHeight().padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
            Text(text = label, style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp))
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

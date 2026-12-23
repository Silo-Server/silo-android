package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.android.ui.theme.SettingsTextStyles
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.catalog.notInterestedCaption
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.viewmodel.NotInterestedListUiState
import org.siloserver.silo.viewmodel.NotInterestedListViewModel

/**
 * Settings → General → Not Interested (web Settings › Personalize): the titles
 * the profile marked, newest first, each with Show in Recommendations.
 */
@Composable
fun SettingsNotInterestedScreen(
    onBackClick: () -> Unit,
    onItemClick: (String) -> Unit,
    viewModel: NotInterestedListViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    LaunchedEffect(viewModel) { viewModel.reloadIfMarked() }
    SettingsPageScaffold(
        title = stringResource(CommonR.string.settings_notInterested_title),
        onBackClick = onBackClick,
        itemGap = TitleGap,
    ) { notInterestedTitles(state, viewModel, onItemClick) }
}

/** The same list in the tablet's detail pane. */
@Composable
internal fun SettingsNotInterestedPane(
    onItemClick: (String) -> Unit,
    viewModel: NotInterestedListViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    LaunchedEffect(viewModel) { viewModel.reloadIfMarked() }
    SettingsSplitDetailLazyColumn(itemGap = TitleGap) { notInterestedTitles(state, viewModel, onItemClick) }
}

private val TitleGap = 10.dp

private fun LazyListScope.notInterestedTitles(
    state: NotInterestedListUiState,
    viewModel: NotInterestedListViewModel,
    onItemClick: (String) -> Unit,
) {
    item(key = "description") {
        SettingsSectionFooter(stringResource(CommonR.string.settings_notInterested_description))
    }
    when {
        state.isLoading -> item(key = "loading") {
            SettingsSection(title = null) {
                SettingsProse(body = stringResource(CommonR.string.settings_notInterested_loading))
            }
        }
        state.loadFailed -> item(key = "load-failed") {
            SettingsSection(title = null) {
                SettingsProse(body = stringResource(CommonR.string.settings_notInterested_loadFailed))
                SettingsButtonRow(
                    label = stringResource(CommonR.string.common_retry),
                    onClick = viewModel::retry,
                    labelColor = SiloOnSurface,
                )
            }
        }
        state.isEmpty -> item(key = "empty") {
            SettingsSection(title = null) {
                SettingsProse(body = stringResource(CommonR.string.settings_notInterested_empty))
            }
        }
        else -> {
            items(state.items, key = { "title-${it.contentId}" }) { item ->
                SettingsSectionCard {
                    NotInterestedRow(
                        item = item,
                        restoring = item.contentId in state.restoring,
                        restoreFailed = item.contentId in state.restoreFailed,
                        onClick = { onItemClick(item.contentId) },
                        onRestore = { viewModel.restore(item.contentId) },
                    )
                }
            }
            if (state.hasMore || state.loadMoreFailed) {
                item(key = "more") {
                    LoadMoreFooter(
                        loadedCount = state.items.size,
                        loading = state.isLoadingMore,
                        failed = state.loadMoreFailed,
                        onLoadMore = viewModel::loadMore,
                    )
                }
            }
        }
    }
}

@Composable
private fun NotInterestedRow(
    item: BrowseItem,
    restoring: Boolean,
    restoreFailed: Boolean,
    onClick: () -> Unit,
    onRestore: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = SettingsDimens.rowHorizontalPadding, vertical = SettingsDimens.rowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ThumbhashImage(
            url = item.posterUrl,
            thumbhash = item.posterThumbhash,
            contentDescription = null,
            defaultArtwork = DefaultArtworkKind.forItemType(item.type),
            modifier = Modifier
                .width(40.dp)
                .height(60.dp)
                .clip(RoundedCornerShape(4.dp))
                // Holds the poster's place while it loads.
                .background(TheatreGlassColors.Glass),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(SettingsDimens.rowLabelGap)) {
            Text(
                text = item.title,
                style = SettingsTextStyles.rowLabel,
                color = SiloOnSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = item.notInterestedCaption(), style = SettingsTextStyles.rowDescription, color = SiloSecondaryText)
            if (restoreFailed) {
                Text(
                    text = stringResource(CommonR.string.settings_notInterested_restoreFailed),
                    style = SettingsTextStyles.rowDescription,
                    color = SiloSecondaryText,
                )
            }
            // Below the text rather than beside it, so a long title or a long
            // translation of the label never squeezes the title column.
            OutlinedButton(
                onClick = onRestore,
                enabled = !restoring,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = SiloOnSurface),
            ) {
                Text(stringResource(CommonR.string.settings_notInterested_restore))
            }
        }
    }
}

/** Loads the next page as it scrolls into view; after a failure, waits for Retry. */
@Composable
private fun LoadMoreFooter(loadedCount: Int, loading: Boolean, failed: Boolean, onLoadMore: () -> Unit) {
    LaunchedEffect(loadedCount, failed) { if (!failed) onLoadMore() }
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        when {
            loading -> CircularProgressIndicator(modifier = Modifier.padding(8.dp).width(24.dp).height(24.dp), strokeWidth = 2.dp)
            failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(CommonR.string.settings_notInterested_loadMoreFailed),
                    style = SettingsTextStyles.rowDescription,
                    color = SiloSecondaryText,
                )
                Spacer(modifier = Modifier.width(8.dp))
                TextButton(onClick = onLoadMore) { Text(stringResource(CommonR.string.common_retry)) }
            }
        }
    }
}

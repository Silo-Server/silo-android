package org.siloserver.silo.tv.ui.screens.detail

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.tv.ui.theme.SiloSecondaryText

/** What a season page says about a failed read, or null when nothing failed. */
@StringRes
internal fun TvItemDetailUiState.seasonLoadErrorRes(): Int? = when {
    seasonsLoadFailed -> CommonR.string.detail_error_loadSeasons
    failedSeason != null -> CommonR.string.detail_error_loadEpisodes
    else -> null
}

/**
 * A failed season or episode read and its Retry, as on tvOS: stacked in the
 * rail's place, or on one line ([inline]) over a rail still showing. Retry
 * looks like the season tabs beside it and keeps focus while it runs.
 */
@Composable
internal fun TvSeasonLoadError(
    @StringRes message: Int,
    inline: Boolean,
    retrying: Boolean,
    onRetry: () -> Unit,
    retryFocus: FocusRequester,
    onRetryFocusChanged: (Boolean) -> Unit,
    /** Set when nothing focusable sits between Retry and the hero. */
    onDirectionUp: (() -> Boolean)?,
    modifier: Modifier = Modifier,
) {
    val text = @Composable { Text(text = stringResource(message), fontSize = 14.sp, color = SiloSecondaryText) }
    val retry = @Composable {
        TvModeTab(
            isSelected = false,
            onActivated = onRetry,
            selectsOnFocus = false,
            modifier = Modifier
                .focusRequester(retryFocus)
                .onFocusChanged { onRetryFocusChanged(it.hasFocus) }
                .onPreviewKeyEvent { event ->
                    event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp && onDirectionUp?.invoke() == true
                },
        ) { labelColor, _ ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (retrying) {
                    CircularProgressIndicator(Modifier.size(14.dp), color = labelColor, strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, tint = labelColor, modifier = Modifier.size(14.dp))
                }
                Text(
                    text = stringResource(CommonR.string.common_retry),
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                    color = labelColor,
                    maxLines = 1,
                )
            }
        }
    }
    if (inline) {
        Row(
            modifier = modifier.padding(horizontal = TvDetailHorizontalInset),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            text()
            retry()
        }
    } else {
        Column(
            modifier = modifier.padding(horizontal = TvDetailHorizontalInset, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            text()
            retry()
        }
    }
}

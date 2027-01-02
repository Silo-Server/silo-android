package org.siloserver.silo.android.ui.screens.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.delay
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.android.ui.components.SiloGlassCapsule
import org.siloserver.silo.android.ui.screens.requests.RequestMediaCard
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.requests.rememberRequestRouter
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.model.request.RequestMediaType
import org.siloserver.silo.model.request.withoutLibraryTitles
import org.siloserver.silo.viewmodel.RequestSearchViewModel
import org.siloserver.silo.common.R as CommonR

@Composable
fun RequestSearchSection(
    glass: HazeState,
    query: String,
    selectedMediaType: MobileSearchMediaType,
    requestsEnabled: Boolean,
    onRequestMediaClick: (mediaType: String, tmdbId: Int) -> Unit,
    onRequestLibraryItemClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RequestSearchViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val router = rememberRequestRouter(koinInject(), onRequestLibraryItemClick, onRequestMediaClick)
    val trimmedQuery = query.trim()
    val requestMediaType = selectedMediaType.toRequestMediaType()
    val canSearchRequests = requestsEnabled && requestMediaType != null && trimmedQuery.length >= 2
    // Until a new filter's own search starts, the results are still the previous filter's.
    val matchingResults = state.results.filter {
        requestMediaType == RequestMediaType.All || it.mediaType == requestMediaType
    }
    val visibleResults = matchingResults.withoutLibraryTitles()
    // Every match is already in the library results, so there is nothing to say here.
    val onlyLibraryMatches = matchingResults.isNotEmpty() && visibleResults.isEmpty()

    LaunchedEffect(requestsEnabled, trimmedQuery, requestMediaType) {
        if (!canSearchRequests) {
            viewModel.onQueryChanged("")
            return@LaunchedEffect
        }
        delay(300)
        viewModel.onMediaTypeChanged(requestMediaType)
        viewModel.onQueryChanged(trimmedQuery)
        viewModel.search()
    }

    val shouldShowSection = visibleResults.isNotEmpty() ||
        state.isLoading ||
        state.error != null ||
        (state.hasSubmittedQuery && state.mediaType == requestMediaType && !onlyLibraryMatches)

    if (!canSearchRequests || !shouldShowSection) return

    Box(modifier.fillMaxWidth().padding(top = 20.dp, bottom = 12.dp)) {
        SiloGlassCapsule(glass, Modifier.matchParentSize(), cornerRadius = 24.dp)
        when {
            visibleResults.isNotEmpty() -> Column(
                modifier = Modifier.padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp))
                    Text(
                        text = stringResource(CommonR.string.search_requests_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                val rowState = rememberLazyListState()
                DeferImagePresentationWhileScrolling(rowState) {
                    LazyRow(
                        state = rowState,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                    ) {
                        items(
                            visibleResults,
                            key = { "${it.mediaType}-${it.tmdbId}" },
                            contentType = { item -> item.mediaType },
                        ) { item ->
                            RequestMediaCard(item = item, onClick = { router.openResult(item) })
                        }
                    }
                }
            }
            state.isLoading -> RequestSearchFeedback(stringResource(CommonR.string.search_requests_checking), showProgress = true)
            state.error != null -> RequestSearchFeedback(state.error?.text() ?: stringResource(CommonR.string.search_requests_failed))
            state.hasSubmittedQuery -> RequestSearchFeedback(stringResource(CommonR.string.search_requests_empty))
        }
    }
}

@Composable
private fun RequestSearchFeedback(
    message: String,
    showProgress: Boolean = false,
) {
    Row(
        modifier = Modifier.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showProgress) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            Icon(Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp))
        }
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Null for a filter with nothing to request: only movies and series can be. */
private fun MobileSearchMediaType.toRequestMediaType(): String? = when (this) {
    MobileSearchMediaType.All -> RequestMediaType.All
    MobileSearchMediaType.Movies -> RequestMediaType.Movie
    MobileSearchMediaType.Series -> RequestMediaType.Series
    MobileSearchMediaType.Audiobooks, MobileSearchMediaType.Reading -> null
}

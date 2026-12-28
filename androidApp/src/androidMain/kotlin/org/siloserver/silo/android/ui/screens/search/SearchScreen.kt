package org.siloserver.silo.android.ui.screens.search

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.TopBarGlassButton
import org.siloserver.silo.android.ui.screens.browse.LoadMoreRetryBar
import org.siloserver.silo.android.ui.screens.browse.LoadMoreRetryBarInset
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.OnViewerAccessChanged
import org.siloserver.silo.common.ui.rememberViewerAccessKey
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.settings.theatreGlassCanvas
import org.siloserver.silo.model.catalog.CatalogBoxSet
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.network.AccessChangeSignals
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.common.R as CommonR

/**
 * The search screen with a search bar and results grid.
 *
 * Shows a search text field at the top, real-time results as the user types
 * (debounced 300ms), and appropriate empty/loading/error states.
 *
 * @param onItemClick Callback with content ID when a result is tapped.
 * @param onPersonClick Callback with person ID when a people result is tapped.
 * @param viewModel The search ViewModel (provided by Koin).
 */
@Composable
fun SearchScreen(
    onItemClick: (String) -> Unit,
    onBoxSetClick: (CatalogBoxSet) -> Unit,
    onPersonClick: (Long) -> Unit,
    onRequestMediaClick: (mediaType: String, tmdbId: Int) -> Unit,
    onRequestLibraryItemClick: (String) -> Unit,
    onBackClick: (() -> Unit)? = null,
    viewModel: SearchViewModel,
    modifier: Modifier = Modifier,
    initialMediaType: MobileSearchMediaType? = null,
) {
    val state by viewModel.uiState.collectAsState()
    val voiceAvailableState = rememberVoiceSearchAvailability()
    val voiceAvailable = voiceAvailableState.value
    val personalDataRepository: PersonalDataRepository = koinInject()
    val requestsFeatureStore: RequestsFeatureStore = koinInject()
    val requestsEnabled by requestsFeatureStore.isEnabled.collectAsState()
    // An access change can add or remove libraries and titles: re-derive the
    // filters and re-run the current query under the new policy.
    val accessChangeSignals: AccessChangeSignals = koinInject()
    val viewerAccessKey = rememberViewerAccessKey(accessChangeSignals)
    OnViewerAccessChanged(accessChangeSignals, viewModel.accessChanges) { viewModel.retry() }
    val availableMediaTypes by produceState(
        initialValue = MobileSearchMediaType.entries.toList(),
        personalDataRepository,
        viewerAccessKey,
    ) {
        value = when (val result = personalDataRepository.listUserLibraries()) {
            is ApiResult.Success -> {
                viewModel.setBoxSetsAvailable(result.data.any { it.boxSetsEnabled })
                MobileSearchMediaType.availableIn(result.data)
            }
            else -> value
        }
    }

    LaunchedEffect(availableMediaTypes) {
        viewModel.setAvailableMediaTypes(availableMediaTypes)
    }

    LaunchedEffect(initialMediaType, state.offeredMediaTypes) {
        viewModel.selectInitialMediaType(initialMediaType)
    }

    val glass = rememberHazeState()
    Scaffold(
        modifier = modifier,
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) { padding ->
        Box(Modifier.fillMaxSize().hazeSource(glass).theatreGlassCanvas())
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (onBackClick != null) {
                    TopBarGlassButton(glass, onBackClick) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(CommonR.string.common_navigateBack))
                    }
                }
                SearchBar(
                    glass = glass,
                    query = state.query,
                    onQueryChanged = { viewModel.onQueryChanged(it) },
                    onClear = { viewModel.clearSearch() },
                    onVoiceQuery = { viewModel.onVoiceQuery(it) },
                    voiceAvailable = voiceAvailable,
                    onVoiceUnavailable = { voiceAvailableState.value = false },
                )
            }

            if (state.isSearching) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (state.query.isNotBlank() && state.offeredMediaTypes.size > 1) {
                // Scrolls sideways when the filters don't fit, as at large text sizes.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .selectableGroup()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.offeredMediaTypes.forEach { type ->
                        val selected = state.mediaType == type
                        FilterChip(
                            selected = selected,
                            onClick = { viewModel.onMediaTypeChanged(type) },
                            label = { Text(stringResource(type.label)) },
                            shape = CircleShape,
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = TheatreGlassColors.Glass,
                                selectedContainerColor = TheatreGlassColors.PillSelected,
                                selectedLabelColor = TheatreGlassColors.PrimaryText,
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selected,
                                borderColor = TheatreGlassColors.GlassBorder,
                                selectedBorderColor = TheatreGlassColors.SecondaryText,
                            ),
                        )
                    }
                }
            }

            @Composable
            fun SearchEmptyState(text: String, subtitle: String, compact: Boolean = false) {
                // Mirrors iOS EmptyStateView preceded by Spacer(minLength: 80).
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(modifier = Modifier.height(if (compact) 24.dp else 80.dp))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
                            modifier = Modifier.size(44.dp),
                        )
                        Text(
                            text = text,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = subtitle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                }
            }

            @Composable
            fun RequestSearchFooter() {
                RequestSearchSection(
                    glass = glass,
                    query = state.query,
                    selectedMediaType = state.mediaType,
                    requestsEnabled = requestsEnabled,
                    onRequestMediaClick = onRequestMediaClick,
                    onRequestLibraryItemClick = onRequestLibraryItemClick,
                )
            }

            when {
                // Titles can answer before people do. Hold off on "No results"
                // until both have, so a person-only match does not flash it.
                // A title error is final and shows at once with its Retry.
                (state.isSearching || (state.isLoadingPeople && state.error == null)) &&
                    state.results.isEmpty() && state.people.isEmpty() && state.boxSets.isEmpty() -> {
                    // Sits in the top part of the content area, matching the
                    // empty state's offset, so it stays visible above the IME
                    // instead of being centred in the space the keyboard covers.
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Spacer(modifier = Modifier.height(80.dp))
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = stringResource(CommonR.string.search_searching),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                !state.hasSearched && state.query.isBlank() -> {
                    SearchEmptyState(
                        text = stringResource(CommonR.string.search_initial),
                        subtitle = stringResource(
                            when {
                                state.showAudiobooks && voiceAvailable -> CommonR.string.search_initialBodyVoice
                                state.showAudiobooks -> CommonR.string.search_initialBodyPhone
                                voiceAvailable -> CommonR.string.search_initialBodyPeopleVoice
                                else -> CommonR.string.search_initialBodyPeople
                            },
                        ),
                    )
                }
                state.error != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Default.ErrorOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(48.dp),
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = state.error?.text().orEmpty(),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            FilledTonalButton(onClick = { viewModel.retry() }) {
                                Text(stringResource(CommonR.string.common_retry))
                            }
                        }
                    }
                }
                state.hasSearched && state.results.isEmpty() && state.people.isEmpty() &&
                    state.boxSets.isEmpty() && !state.isSearching -> {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    ) {
                        SearchEmptyState(
                            text = stringResource(CommonR.string.search_empty),
                            subtitle = stringResource(CommonR.string.search_emptyBody),
                            compact = requestsEnabled && state.query.trim().length >= 2,
                        )
                        RequestSearchFooter()
                    }
                }
                else -> {
                    Box(modifier = Modifier.fillMaxSize()) {
                        SearchResults(
                            results = state.results,
                            boxSets = state.boxSets,
                            people = state.people,
                            total = state.total,
                            totalExact = state.totalExact,
                            isSearching = state.isSearching,
                            // A failed page waits for Retry instead of re-firing as the grid settles.
                            hasMore = state.hasMore && state.loadMoreError == null,
                            onItemClick = onItemClick,
                            onBoxSetClick = onBoxSetClick,
                            onPersonClick = onPersonClick,
                            onLoadMore = { viewModel.loadMore() },
                            bottomContentInset = if (state.loadMoreError != null) LoadMoreRetryBarInset else 0.dp,
                            modifier = Modifier.fillMaxSize(),
                            footer = { RequestSearchFooter() },
                        )
                        if (state.loadMoreError != null) {
                            LoadMoreRetryBar(
                                onRetry = viewModel::loadMore,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

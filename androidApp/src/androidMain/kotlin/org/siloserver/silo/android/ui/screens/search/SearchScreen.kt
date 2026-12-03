package org.siloserver.silo.android.ui.screens.search

import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.catalog.CatalogBoxSet
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.components.SiloTopBar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.navigation.MediaMode
import org.siloserver.silo.model.navigation.MediaModeCapabilities
import org.siloserver.silo.model.navigation.mobileMediaModeCapabilities
import org.siloserver.silo.model.feature.RequestsFeatureStore
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.PersonalDataRepository
import org.koin.compose.koinInject
import org.siloserver.silo.common.ui.OnViewerAccessChanged
import org.siloserver.silo.common.ui.rememberViewerAccessKey
import org.siloserver.silo.network.AccessChangeSignals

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
    // media modes and re-run the current query under the new policy.
    val accessChangeSignals: AccessChangeSignals = koinInject()
    val viewerAccessKey = rememberViewerAccessKey(accessChangeSignals)
    OnViewerAccessChanged(accessChangeSignals, viewModel.accessChanges) { viewModel.retry() }
    val availableModes by produceState(
        initialValue = MediaModeCapabilities(
            listOf(
                MediaMode.Video,
                MediaMode.Audio,
                MediaMode.Reading,
            ),
        ).mobileModes(),
        personalDataRepository,
        viewerAccessKey,
    ) {
        value = when (val result = personalDataRepository.listUserLibraries()) {
            is ApiResult.Success -> {
                viewModel.setBoxSetsAvailable(result.data.any { it.boxSetsEnabled })
                result.data.mobileMediaModeCapabilities().mobileModes()
            }
            else -> value
        }
    }

    LaunchedEffect(availableModes) {
        viewModel.setAvailableModes(availableModes)
    }

    LaunchedEffect(initialMediaType, state.availableMediaTypes) {
        viewModel.selectInitialMediaType(initialMediaType)
    }

    Scaffold(
        topBar = {
            if (onBackClick != null) {
                SiloTopBar(
                    title = stringResource(CommonR.string.nav_search),
                    onBackClick = onBackClick,
                )
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // Silo+: remember searches that found something.
            org.siloserver.silo.common.plus.SiloPlusSearchHistory.ensureLoaded(androidx.compose.ui.platform.LocalContext.current)
            org.siloserver.silo.common.plus.RememberSearch(state.query, found = state.results.isNotEmpty() || state.people.isNotEmpty() || state.boxSets.isNotEmpty())
            SearchBar(
                query = state.query,
                onQueryChanged = { viewModel.onQueryChanged(it) },
                onClear = { viewModel.clearSearch() },
                onVoiceQuery = { viewModel.onVoiceQuery(it) },
                voiceAvailable = voiceAvailable,
                onVoiceUnavailable = { voiceAvailableState.value = false },
            )

            if (state.isSearching) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (state.query.isNotBlank() && state.availableMediaTypes.size > 1) {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                ) {
                    state.availableMediaTypes.forEachIndexed { index, type ->
                        SegmentedButton(
                            selected = state.mediaType == type,
                            onClick = { viewModel.onMediaTypeChanged(type) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = state.availableMediaTypes.size,
                            ),
                            label = { Text(stringResource(type.label)) },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            @Composable
            fun SearchEmptyState(text: String, subtitle: String) {
                // Mirrors iOS EmptyStateView preceded by Spacer(minLength: 80).
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(modifier = Modifier.height(80.dp))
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
                Column {
                // Silo+: the same search on every connected Emby and Jellyfin server.
                org.siloserver.silo.common.emby.MediaServerSearchSection(
                    query = state.query,
                    tv = false,
                    silo = state.results.map { org.siloserver.silo.common.emby.SiloTitle(it.contentId, it.title, it.year, it.type, it.posterUrl) },
                    textColor = MaterialTheme.colorScheme.onSurface,
                    subtleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    accent = MaterialTheme.colorScheme.primary,
                    horizontalPadding = 16.dp,
                )
                RequestSearchSection(
                    query = state.query,
                    selectedMediaType = state.mediaType,
                    requestsEnabled = requestsEnabled,
                    onRequestMediaClick = onRequestMediaClick,
                    onRequestLibraryItemClick = onRequestLibraryItemClick,
                )
                }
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
                !state.hasSearched && state.query.isBlank() && org.siloserver.silo.common.plus.SiloPlusSearchHistory.items.isNotEmpty() -> {
                    // Silo+: recent searches, tap one to search it again.
                    org.siloserver.silo.common.plus.RecentSearches(
                        onPick = { viewModel.onQueryChanged(it) },
                        tv = false,
                        textColor = MaterialTheme.colorScheme.onSurface,
                        subtleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        accent = MaterialTheme.colorScheme.primary,
                        chipColor = MaterialTheme.colorScheme.surfaceVariant,
                        horizontalPadding = 16.dp,
                    )
                }
                !state.hasSearched && state.query.isBlank() -> {
                    SearchEmptyState(
                        text = stringResource(CommonR.string.search_initial),
                        subtitle = if (voiceAvailable) {
                            stringResource(CommonR.string.search_initialBodyVoice)
                        } else {
                            stringResource(CommonR.string.search_initialBodyPhone)
                        },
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
                    Column(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.weight(1f)) {
                            SearchEmptyState(
                                text = stringResource(CommonR.string.search_empty),
                                subtitle = stringResource(CommonR.string.search_emptyBody),
                            )
                        }
                        RequestSearchFooter()
                    }
                }
                else -> {
                    SearchResults(
                        results = state.results,
                        boxSets = state.boxSets,
                        people = state.people,
                        total = state.total,
                        totalExact = state.totalExact,
                        isSearching = state.isSearching,
                        hasMore = state.hasMore,
                        onItemClick = onItemClick,
                        onBoxSetClick = onBoxSetClick,
                        onPersonClick = onPersonClick,
                        onLoadMore = { viewModel.loadMore() },
                        modifier = Modifier.fillMaxSize(),
                        footer = { RequestSearchFooter() },
                    )
                }
            }
        }
    }
}

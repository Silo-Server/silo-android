package org.siloserver.silo.tv.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.livetv.rememberLiveTvFormat
import org.siloserver.silo.common.livetv.rememberLiveTvHomeRows
import org.siloserver.silo.livetv.LiveTvHomeRow
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.tv.ui.components.TvErrorScreen
import org.siloserver.silo.tv.ui.components.TvLoadingScreen
import org.siloserver.silo.tv.ui.components.TvMediaCardActions
import org.siloserver.silo.tv.ui.components.TvSkylineDetailPrefetchTarget
import org.siloserver.silo.tv.ui.components.TvSkylineSectionFeed
import org.siloserver.silo.tv.ui.components.isTvContinueWatchingRow
import org.siloserver.silo.tv.ui.components.isTvProgressRow
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.TvObservedFocusResult
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.screens.livetv.TvOnNowCard
import org.siloserver.silo.tv.ui.shell.TvLiveNavigation
import org.siloserver.silo.viewmodel.HomeDismissal
import org.siloserver.silo.viewmodel.HomeViewModel

internal fun shouldShowHomeEmptyState(
    isLoading: Boolean,
    error: UiText?,
    visibleSectionCount: Int,
): Boolean = !isLoading && error == null && visibleSectionCount == 0

/**
 * Android TV Home screen: the Skyline landing, matching tvOS Home by rendering
 * all visible non-empty server sections through the shared `TvSkylineSectionFeed`.
 */
@Composable
fun TvHomeScreen(
    /**
     * Opens a title's detail, in the row's library when the row names one
     * ([ResolvedSection.libraryIdInt]), as that library's page does.
     */
    onItemClick: (contentId: String, libraryId: Int?) -> Unit,
    onItemDetailSelection: (
        contentId: String,
        seasonNumber: Int?,
        episodeContentId: String?,
        libraryId: Int?,
    ) -> Unit = { contentId, _, _, libraryId -> onItemClick(contentId, libraryId) },
    onPlayItem: (contentId: String, type: String?, resumePositionSeconds: Double?, libraryId: Int?) -> Unit =
        { _, _, _, _ -> },
    onSeeAll: () -> Unit = {},
    onOpenForYou: () -> Unit = {},
    /** Opens a row's full page from its "Explore all" card. */
    onExploreSection: ((ResolvedSection) -> Unit)? = null,
    onOpenSettings: () -> Unit = {},
    onInitialContentFocus: () -> Unit = {},
    focusRequest: Int = 0,
    detailReturnFocusRequest: Int = 0,
    detailReturnCardFocusRequester: FocusRequester? = null,
    firstRowFocusRequester: FocusRequester? = null,
    firstRowContainerFocusRequester: FocusRequester? = null,
    onFirstRowFocusChanged: (Boolean) -> Unit = {},
    shouldRefreshOnResume: () -> Boolean = { true },
    onContentUpFallbackChanged: ((((Boolean) -> Boolean)?) -> Unit)? = null,
    /** Opens a card of a row of collections. */
    onCollectionClick: ((SectionCollectionCard) -> Unit)? = null,
    /**
     * The libraries TV shows this profile, whose server collections Home's
     * rows may show; null until they are known, which shows none. See
     * [withTvShownCollections].
     */
    homeCollectionLibraryIds: Set<Int>? = null,
    liveNavigation: TvLiveNavigation? = null,
    onOpenLiveRow: () -> Unit = {},
    /** See [TvSkylineSectionFeed]. */
    viewerMoved: () -> Boolean = { false },
    viewModel: HomeViewModel = koinViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    // The server already orders and hides rows for this profile, so Home
    // shows its populated rows in that order. A split-off Continue Listening
    // row sits right after the row it came from.
    val catalogSections = remember(state.sections, homeCollectionLibraryIds) {
        state.sections.normalizeTvHomeSections()
            .withTvShownCollections(homeCollectionLibraryIds)
            .filter { it.hasCards }
    }

    val liveStore: LiveTvStore = org.koin.compose.koinInject()
    val generation = liveStore.homeRowsGeneration.collectAsState().value
    val live = rememberLiveTvHomeRows(liveStore, liveNavigation, catalogSections.map { it.id }) {
        liveNavigation?.takeHomeRows(it).orEmpty()
    }
    val placements = live.placements
    val liveBySection = remember(placements) { placements.values.flatten().associateBy { LIVE_HOME_PREFIX + it.row.id } }
    val openLiveRow: (TvLiveNavigation.HomeRequest) -> Unit = { request ->
        if (liveNavigation != null && liveStore.homeRowsAvailable.value && liveStore.homeRowsGeneration.value == generation) {
            liveNavigation.openFromHome(request, liveBySection.values, generation)
            onOpenLiveRow()
        }
    }
    val onNow = stringResource(CommonR.string.tv_view_onNow)
    val offAir = stringResource(CommonR.string.tv_onNow_offAir)
    val visibleSections = remember(catalogSections, placements, onNow, offAir) {
        catalogSections.withLiveRows(placements, onNow, offAir)
    }
    val zone by liveStore.chosenTimeZone.collectAsState()

    // TV has no pull-to-refresh, so ON_RESUME is the only manual freshness
    // path — refresh quietly whenever the user returns to Home (e.g. after
    // finishing playback), complementing the realtime socket. While Home is
    // paused (the player, a detail page or another tab covers it) realtime
    // updates wait, so a large Home is not re-read beside the player's buffer.
    androidx.lifecycle.compose.LifecycleResumeEffect(viewModel) {
        val refreshAllowed = shouldRefreshOnResume()
        viewModel.onShown(refreshOnResume = refreshAllowed, deferPendingRefresh = !refreshAllowed)
        onPauseOrDispose { viewModel.onHidden() }
    }
    // A return from a detail page skips the resume refresh until the shell has
    // restored focus. An update that waited while Home was hidden runs then.
    val refreshAllowed = shouldRefreshOnResume()
    LaunchedEffect(refreshAllowed) {
        if (refreshAllowed) viewModel.runPendingRealtimeRefresh()
    }

    when {
        state.isLoading && state.sections.isEmpty() -> TvLoadingScreen(
            modifier = Modifier.background(MaterialTheme.colorScheme.background),
        )
        state.error != null && state.sections.isEmpty() -> TvErrorScreen(
            message = state.error!!.text(),
            onRetry = viewModel::loadSections,
            modifier = Modifier.background(MaterialTheme.colorScheme.background),
        )
        shouldShowHomeEmptyState(state.isLoading, state.error, visibleSections.size) ->
            TvHomeEmptyState(
                onOpenSettings = onOpenSettings,
                sectionsHiddenByPreference = state.hasHiddenRows,
                onRefresh = viewModel::loadSections,
                focusRequester = firstRowFocusRequester,
                focusRequest = focusRequest,
                onInitialContentFocus = onInitialContentFocus,
            )
        else -> TvHomeContent(
            sections = visibleSections,
            liveRows = liveBySection,
            liveRowsPending = live.pending,
            viewerMoved = viewerMoved,
            zone = zone,
            onOpenLiveRow = openLiveRow,
            sectionsFullyResolved = state.sectionsFullyResolved,
            onItemClick = onItemClick,
            onItemDetailSelection = onItemDetailSelection,
            onPlayItem = onPlayItem,
            onSeeAll = onSeeAll,
            onOpenForYou = onOpenForYou,
            onExploreSection = { section ->
                val live = liveBySection[section.id]
                if (live != null) openLiveRow(TvLiveNavigation.HomeRequest(live.row)) else onExploreSection?.invoke(section)
            },
            onInitialContentFocus = onInitialContentFocus,
            focusRequest = focusRequest,
            detailReturnFocusRequest = detailReturnFocusRequest,
            detailReturnCardFocusRequester = detailReturnCardFocusRequester,
            firstRowFocusRequester = firstRowFocusRequester,
            firstRowContainerFocusRequester = firstRowContainerFocusRequester,
            onFirstRowFocusChanged = onFirstRowFocusChanged,
            onContentUpFallbackChanged = onContentUpFallbackChanged,
            onCollectionClick = onCollectionClick,
            onSetWatched = viewModel::setWatched,
            onMarqueeTranslated = viewModel::refreshFromRealtime,
            onToggleFavorite = viewModel::toggleFavorite,
            onToggleWatchlist = viewModel::toggleWatchlist,
            onRemoveFromHome = viewModel::dismissFromHome,
        )
    }
}

@Composable
private fun TvHomeEmptyState(
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
    sectionsHiddenByPreference: Boolean,
    focusRequester: FocusRequester?,
    focusRequest: Int,
    onInitialContentFocus: () -> Unit,
) {
    val refreshFocusRequester = focusRequester ?: remember { FocusRequester() }
    var homeContentHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(focusRequest) {
        val landed = requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = refreshFocusRequester::requestFocus,
            isFocused = { homeContentHasFocus },
        )
        if (landed == TvObservedFocusResult.Focused) onInitialContentFocus()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onFocusChanged { homeContentHasFocus = it.hasFocus }
            .background(MaterialTheme.colorScheme.background)
            .padding(48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = if (sectionsHiddenByPreference) {
                    stringResource(CommonR.string.home_hiddenSections)
                } else {
                    stringResource(CommonR.string.home_empty)
                },
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = if (sectionsHiddenByPreference) {
                    stringResource(CommonR.string.home_hiddenSectionsBodyTv)
                } else {
                    stringResource(CommonR.string.home_emptyBody)
                },
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = if (sectionsHiddenByPreference) onOpenSettings else onRefresh,
                modifier = Modifier.focusRequester(refreshFocusRequester),
                contentPadding = PaddingValues(horizontal = 32.dp, vertical = 12.dp),
            ) {
                Text(
                    text = if (sectionsHiddenByPreference) {
                        stringResource(CommonR.string.home_openSettings)
                    } else {
                        stringResource(CommonR.string.states_refresh)
                    },
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
private fun TvHomeContent(
    liveRows: Map<String, LiveTvHomeRow>,
    liveRowsPending: Boolean,
    viewerMoved: () -> Boolean,
    zone: String?,
    onOpenLiveRow: (TvLiveNavigation.HomeRequest) -> Unit,
    sections: List<ResolvedSection>,
    onItemClick: (contentId: String, libraryId: Int?) -> Unit,
    onItemDetailSelection: (String, Int?, String?, Int?) -> Unit,
    onPlayItem: (contentId: String, type: String?, resumePositionSeconds: Double?, libraryId: Int?) -> Unit,
    onSeeAll: () -> Unit = {},
    onOpenForYou: () -> Unit = {},
    onExploreSection: ((ResolvedSection) -> Unit)? = null,
    onInitialContentFocus: () -> Unit,
    focusRequest: Int,
    detailReturnFocusRequest: Int,
    detailReturnCardFocusRequester: FocusRequester?,
    firstRowFocusRequester: FocusRequester?,
    firstRowContainerFocusRequester: FocusRequester?,
    onFirstRowFocusChanged: (Boolean) -> Unit,
    onContentUpFallbackChanged: ((((Boolean) -> Boolean)?) -> Unit)?,
    onCollectionClick: ((SectionCollectionCard) -> Unit)? = null,
    onSetWatched: (String, Boolean) -> Unit = { _, _ -> },
    onToggleFavorite: (String, Boolean) -> Unit = { _, _ -> },
    onToggleWatchlist: (String, Boolean) -> Unit = { _, _ -> },
    onRemoveFromHome: (SectionItem) -> Unit = {},
    sectionsFullyResolved: Boolean = true,
    onMarqueeTranslated: () -> Unit = {},
) {
    // Only composed station cards read this clock. Ticks never invalidate Home's network requests.
    var clock by remember { mutableLongStateOf(System.currentTimeMillis()) }
    if (liveRows.isNotEmpty()) LaunchedEffect(Unit) {
        while (true) {
            clock = System.currentTimeMillis()
            delay(15_000)
        }
    }
    TvSkylineSectionFeed(
        customCardForSection = { section, armReturn ->
            val live = liveRows[section.id]
            if (live == null) null else { item, modifier ->
                val entry = live.onNow.items.first { LIVE_HOME_PREFIX + it.channel.id == item.contentId }
                val format = rememberLiveTvFormat(zone, live.onNow.utcOffsets)
                TvOnNowCard(
                    entry = entry, playing = false, format = format,
                    nowMs = clock + live.onNow.clockOffsetMs,
                    modifier = modifier.width(196.dp),
                    onWatch = {
                        armReturn(item)
                        onOpenLiveRow(TvLiveNavigation.HomeRequest(live.row, watchId = entry.channel.id))
                    },
                    onDetails = {
                        armReturn(item)
                        onOpenLiveRow(TvLiveNavigation.HomeRequest(live.row, details = entry))
                    },
                )
            }
        },
        firstRowPending = liveRowsPending,
        viewerMoved = viewerMoved,
        onMarqueeTranslated = onMarqueeTranslated,
        onCollectionClick = onCollectionClick,
        surfaceKey = "home",
        // tvOS Home drops the foreground marquee + row band by 56pt while
        // keeping the ambient art and top navigation fixed (28dp at TV scale).
        contentVerticalOffset = 28.dp,
        sections = sections,
        sectionsComplete = sectionsFullyResolved,
        onItemClick = { contentId -> onItemClick(contentId, null) },
        focusRequest = focusRequest,
        detailReturnFocusRequest = detailReturnFocusRequest,
        detailReturnCardFocusRequester = detailReturnCardFocusRequester,
        firstRowFocusRequester = firstRowFocusRequester,
        firstRowContainerRequester = firstRowContainerFocusRequester,
        onFirstRowFocusChanged = onFirstRowFocusChanged,
        onInitialContentFocus = onInitialContentFocus,
        onContentUpFallbackChanged = onContentUpFallbackChanged,
        iconForSection = { section ->
            if (section.isTvProgressRow()) Icons.Filled.PlayCircle else null
        },
        onSeeAllClickForSection = { section ->
            if (section.isForYouRow()) onOpenForYou else null
        },
        onExploreAllForSection = onExploreSection,
        showProgressForSection = { section ->
            section.isTvProgressRow()
        },
        styleForSection = { section ->
            section.tvHomeRowStyle()
        },
        clickActionForSection = { section, item ->
            val libraryId = section.libraryIdInt
            if (section.isTvContinueWatchingRow()) {
                {
                    val target = item.tvContinueWatchingDetailTarget()
                    onItemDetailSelection(
                        target.contentId,
                        target.seasonNumber,
                        target.episodeContentId,
                        libraryId,
                    )
                }
            } else {
                libraryId?.let { { onItemClick(item.contentId, it) } }
            }
        },
        priorityDetailPrefetchTargetForSection = { section, item ->
            // A row in one library opens its detail there, which skips the
            // unscoped reads this prefetch warms.
            if (section.isTvContinueWatchingRow() && section.libraryIdInt == null) {
                item.tvContinueWatchingPrefetchTarget()
            } else {
                null
            }
        },
        cardActions = tvSectionCardActions(
            onPlayItem = onPlayItem,
            onSetWatched = onSetWatched,
            onToggleFavorite = onToggleFavorite,
            onToggleWatchlist = onToggleWatchlist,
            onRemoveFromHome = onRemoveFromHome,
        ),
    )
}

/** Home and a library's Recommended rows offer the same actions for the same card. */
@Composable
internal fun tvSectionCardActions(
    onPlayItem: (String, String?, Double?, Int?) -> Unit,
    onSetWatched: (String, Boolean) -> Unit,
    onToggleFavorite: (String, Boolean) -> Unit,
    onToggleWatchlist: (String, Boolean) -> Unit,
    onRemoveFromHome: (SectionItem) -> Unit,
): (ResolvedSection, SectionItem) -> TvMediaCardActions {
    val resumeText = stringResource(CommonR.string.cardMenu_resume)
    val playText = stringResource(CommonR.string.cardMenu_play)
    return { section, item ->
        val isContinueWatching = section.isTvContinueWatchingRow()
        val dismissal = if (section.isTvProgressRow()) HomeDismissal.of(item) else null
        TvMediaCardActions(
            onPlay = if (isContinueWatching) {
                {
                    onPlayItem(
                        item.contentId,
                        item.type,
                        item.positionSeconds,
                        section.libraryIdInt,
                    )
                }
            } else {
                null
            },
            playLabel = if (item.positionSeconds != null) resumeText else playText,
            onSetWatched = { watched -> onSetWatched(item.contentId, watched) },
            onToggleFavorite = { fav -> onToggleFavorite(item.contentId, fav) },
            onToggleWatchlist = { wl -> onToggleWatchlist(item.contentId, wl) },
            onRemoveFromHome = dismissal?.let { { onRemoveFromHome(item) } },
            removeFromHomeLabel = dismissal?.menuLabel.orEmpty(),
        )
    }
}

internal data class TvContinueWatchingDetailTarget(
    val contentId: String,
    val seasonNumber: Int? = null,
    val episodeContentId: String? = null,
)

/** Opens episode progress on the combined Series page; movies keep their own detail. */
internal fun SectionItem.tvContinueWatchingDetailTarget(): TvContinueWatchingDetailTarget {
    val seriesContentId = seriesId?.takeIf { it.isNotBlank() }
    val isEpisode = type.equals("episode", ignoreCase = true) || episodeNumber != null
    return if (isEpisode && seriesContentId != null && seasonNumber != null) {
        TvContinueWatchingDetailTarget(
            contentId = seriesContentId,
            seasonNumber = seasonNumber,
            episodeContentId = contentId,
        )
    } else {
        TvContinueWatchingDetailTarget(contentId = contentId)
    }
}

/** Warms exactly what the Continue Watching Select action will open. */
internal fun SectionItem.tvContinueWatchingPrefetchTarget(): TvSkylineDetailPrefetchTarget {
    val navigation = tvContinueWatchingDetailTarget()
    return TvSkylineDetailPrefetchTarget(
        detailContentId = navigation.contentId,
        seriesId = navigation.contentId.takeIf { navigation.episodeContentId != null },
        seasonNumber = navigation.seasonNumber,
        episodeContentId = navigation.episodeContentId,
    )
}

private fun ResolvedSection.isForYouRow(): Boolean {
    val type = sectionType.lowercase()
    return type == "for_you" ||
        type == "foryou" ||
        type == "recommendations" ||
        title.equals("for you", ignoreCase = true) ||
        title.equals("recommended for you", ignoreCase = true)
}

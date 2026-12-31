package org.siloserver.silo.android.ui.screens.home

import android.widget.Toast
import org.siloserver.silo.model.catalog.seriesHeroBackdrop
import org.siloserver.silo.domain.settings.CatalogLanguageRevision
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.imageLoader
import coil3.request.ImageRequest
import org.siloserver.silo.android.ui.navigation.OnTabReselected
import org.siloserver.silo.android.ui.navigation.ReportBottomNavPageTop
import org.siloserver.silo.android.ui.navigation.SmallVideoEndedEffect
import org.siloserver.silo.android.ui.components.TabContentGap
import org.siloserver.silo.android.ui.components.TabContentTop
import org.siloserver.silo.android.ui.components.TabHeaderPillGap
import org.siloserver.silo.android.ui.components.TopBarEdgeMargin
import org.siloserver.silo.android.ui.components.TopBarRemoteControl
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import org.siloserver.silo.android.ui.theme.siloPageBackdrop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import org.siloserver.silo.android.ui.components.CustomizeRowsButton
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.components.MediaRowsSkeleton
import org.siloserver.silo.android.ui.components.ProfileMenu
import org.siloserver.silo.android.ui.components.MainAppTopBar
import org.siloserver.silo.android.ui.components.RowTitleAction
import org.siloserver.silo.android.ui.components.rememberTabHeaderScrim
import org.siloserver.silo.android.ui.screens.profiles.ProfileAvatar
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.diagnostics.DiagnosticsHomeContentState
import org.siloserver.silo.common.diagnostics.DiagnosticsHomeLogger
import org.siloserver.silo.common.diagnostics.DiagnosticsHomeScrollRegion
import org.siloserver.silo.common.diagnostics.DiagnosticsListLogger
import org.siloserver.silo.common.diagnostics.DiagnosticsListSnapshot
import org.siloserver.silo.common.diagnostics.DiagnosticsListSurface
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.common.ui.components.avatarRef
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.livetv.TvHomeRow
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.common.livetv.rememberLiveTvHomeRows
import org.siloserver.silo.android.ui.screens.livetv.HomeOnNowRow
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.viewmodel.HomeViewModel
import org.siloserver.silo.viewmodel.HomeSectionsEditorViewModel
import org.siloserver.silo.viewmodel.SectionPageEditor
import org.siloserver.silo.android.ui.navigation.LocalBottomChromeInset
import org.siloserver.silo.android.ui.navigation.LocalHeroSourceHandoff
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.repository.CatalogRepository
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.screens.profiles.LocalProfileOpeningCover
import org.koin.compose.viewmodel.koinViewModel
import org.siloserver.silo.common.i18n.text

internal data class SeriesWarmTarget(
    val seriesId: String,
    val seasonNumber: Int?,
    val episodeContentId: String,
)

private const val NEXT_UP_ROW_ID = "system-next-up"

private data class WarmedSeriesArtwork(
    val url: String?,
    val thumbhash: String?,
)

/**
 * Phone Home screen.
 *
 * Mirrors iOS `HomeView.swift` (phone) 1:1: the fixed charcoal page canvas (no hero —
 * a `featured` section renders as an ordinary row in its server order; the
 * phone apps have no hero surface at all). The wordmark scrolls with the
 * sections while the search and profile actions stay pinned.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onLiveTvClick: ((TvHomeRow?) -> Unit)?,
    onLiveChannelClick: (TvHomeRow, String) -> Unit,
    /** Opens a title's detail, in the row's library when the row names one ([ResolvedSection.libraryIdInt]). */
    onItemClick: (contentId: String, libraryId: Int?) -> Unit,
    onContinueWatchingItemClick: (item: SectionItem, libraryId: Int?) -> Unit,
    onPlayClick: (contentId: String, resumePositionSeconds: Double?, libraryId: Int?) -> Unit,
    /** Opens a row's full page ("Explore all"). */
    onExploreSection: ((org.siloserver.silo.model.section.ResolvedSection) -> Unit)? = null,
    /** Opens a card of a row of collections. */
    onCollectionClick: ((org.siloserver.silo.model.section.SectionCollectionCard) -> Unit)? = null,
    viewModel: HomeViewModel,
    activeProfile: Profile?,
    onSearchClick: () -> Unit,
    remoteControl: TopBarRemoteControl,
    onRequestsClick: (() -> Unit)?,
    onWatchPartyClick: (() -> Unit)?,
    onSettingsClick: () -> Unit,
    onSignOutClick: (removeServer: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsState()
    val profileCover = LocalProfileOpeningCover.current
    LaunchedEffect(state.initialLoadFinished) { if (state.initialLoadFinished) profileCover?.onHomeLoaded() }
    androidx.lifecycle.compose.LifecycleResumeEffect(viewModel) {
        viewModel.onShown(refreshOnResume = true)
        onPauseOrDispose { viewModel.onHidden() }
    }
    SmallVideoEndedEffect(viewModel::refreshFromRealtime)
    val serverRegistry: ServerRegistry = koinInject()
    val activeServerId by serverRegistry.activeServerId.collectAsState()
    val activeEntry by serverRegistry.activeEntry.collectAsState()
    val sections = state.sections
    val profileScopeId = activeEntry?.profileId ?: activeProfile?.id
    val activeAccountId = activeEntry?.accountId
    // No hero billboard on phone (matches iOS): a `featured` section is just
    // another row. The server already orders and hides rows for this
    // profile, so Home shows its populated rows exactly in that order.
    val regularSections = remember(sections) { sections.filter { it.hasCards } }
    val liveRows = rememberLiveTvHomeRows(
        store = koinInject<LiveTvStore>(),
        identity = profileScopeId?.let { Triple(activeServerId, activeAccountId, it) },
        sectionIds = regularSections.map { it.id },
    ).placements
    val emptyHome = regularSections.isEmpty() && liveRows.isEmpty()
    val context = LocalContext.current
    val catalogRepository: CatalogRepository = koinInject()
    val catalogLanguage: CatalogLanguageRevision = koinInject()
    val languageRevision by catalogLanguage.revision.collectAsState()
    val heroHandoff = LocalHeroSourceHandoff.current
    val tapWarmupScope = rememberCoroutineScope()
    val seriesWarmTargets = remember(regularSections) {
        regularSections
            .asSequence()
            // A row in one library opens its series there, which skips the
            // unscoped reads this warms (see the tap warm-up below).
            .filter { section ->
                section.libraryIdInt == null &&
                    section.sectionType in setOf("continue_watching", "in_progress", "next_up")
            }
            .flatMap { it.items.asSequence() }
            .mapNotNull { item ->
                val seriesId = item.seriesId?.takeIf { it.isNotBlank() }
                if (!item.type.equals("episode", ignoreCase = true) || seriesId == null) {
                    null
                } else {
                    SeriesWarmTarget(
                        seriesId = seriesId,
                        seasonNumber = item.seasonNumber,
                        episodeContentId = item.contentId,
                    )
                }
            }
            .distinctBy { it.seriesId }
            // Warming the visible runway covers the row without turning Home
            // into an unbounded metadata crawl for very large histories.
            .take(4)
            .toList()
    }
    var warmedSeriesArtwork by remember(activeServerId, activeAccountId, profileScopeId, languageRevision) {
        mutableStateOf<Map<String, WarmedSeriesArtwork>>(emptyMap())
    }
    LaunchedEffect(activeServerId, activeAccountId, profileScopeId, languageRevision, seriesWarmTargets) {
        // Warm each Continue Watching and Next Up series in row order. Within one
        // title, its parent detail, exact episode and selector data run in
        // parallel. CatalogRepository keeps these calls alive/single-flight if
        // the user taps while this effect is still awaiting them.
        for (target in seriesWarmTargets) {
            coroutineScope {
                val parentDetail = async {
                    catalogRepository.warmItemDetail(target.seriesId)
                }
                val seasons = async {
                    catalogRepository.warmSeasons(target.seriesId)
                }
                val episodes = async {
                    target.seasonNumber?.let { seasonNumber ->
                        catalogRepository.warmEpisodes(target.seriesId, seasonNumber)
                    }
                }
                val episodeDetail = async {
                    catalogRepository.warmItemDetail(target.episodeContentId)
                }

                val resolvedParent = when (val result = parentDetail.await()) {
                    is ApiResult.Success -> result.data
                    else -> null
                }
                if (resolvedParent != null) {
                    val artwork = WarmedSeriesArtwork(
                        url = resolvedParent.backdropUrl ?: resolvedParent.posterUrl,
                        thumbhash = resolvedParent.backdropThumbhash
                            ?: resolvedParent.posterThumbhash,
                    )
                    warmedSeriesArtwork = warmedSeriesArtwork + (target.seriesId to artwork)
                    artwork.url?.takeIf { it.isNotBlank() }?.let { artworkUrl ->
                        context.imageLoader.enqueue(
                            ImageRequest.Builder(context)
                                .data(artworkUrl)
                                .size(
                                    context.resources.displayMetrics.widthPixels.coerceAtLeast(1),
                                    context.resources.displayMetrics.heightPixels.coerceAtLeast(1),
                                )
                                .build(),
                        )
                    }
                }
                seasons.await()
                episodes.await()
                episodeDetail.await()
            }
        }
    }
    // iOS Home no longer samples the centered Continue Watching artwork; it
    // sits on the fixed page canvas so scrolling the row never recolors the
    // page (silo-apple PR #222).
    val diagnosticsContentState = when {
        state.isLoading && emptyHome -> DiagnosticsHomeContentState.LOADING
        state.error != null && emptyHome -> DiagnosticsHomeContentState.ERROR
        emptyHome -> DiagnosticsHomeContentState.EMPTY
        else -> DiagnosticsHomeContentState.READY
    }
    LaunchedEffect(diagnosticsContentState) {
        DiagnosticsHomeLogger.content(diagnosticsContentState)
    }
    val diagnosticsListSnapshot = remember(regularSections, state.sectionsFullyResolved) {
        DiagnosticsListSnapshot.fromKeys(
            keys = regularSections.map { it.id },
            rowKeys = regularSections.map { section -> section.items.map { it.contentId } },
            fullyResolved = state.sectionsFullyResolved,
        )
    }
    LaunchedEffect(diagnosticsListSnapshot, diagnosticsContentState) {
        if (diagnosticsContentState == DiagnosticsHomeContentState.READY) {
            DiagnosticsListLogger.snapshot(DiagnosticsListSurface.PHONE_HOME, diagnosticsListSnapshot)
        }
    }

    val listState = rememberLazyListState()
    ReportBottomNavPageTop(listState)
    OnTabReselected { listState.animateScrollToItem(0) }
    val currentDiagnosticsSections by rememberUpdatedState(regularSections)
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                val currentSections = currentDiagnosticsSections
                val sectionCount = currentSections.size
                val firstVisibleItem = listState.firstVisibleItemIndex
                val firstKey = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key
                val visibleRowOrdinal = currentSections.indexOfFirst { it.id == firstKey }.takeIf { it >= 0 }
                val region = when {
                    sectionCount == 0 -> DiagnosticsHomeScrollRegion.UNKNOWN
                    firstVisibleItem <= 1 -> DiagnosticsHomeScrollRegion.TOP
                    firstVisibleItem >= listState.layoutInfo.totalItemsCount - 2 -> DiagnosticsHomeScrollRegion.END
                    else -> DiagnosticsHomeScrollRegion.CONTENT
                }
                DiagnosticsHomeLogger.scroll(
                    scrolling = scrolling,
                    region = region,
                    visibleRowOrdinal = visibleRowOrdinal,
                    rawSectionType = visibleRowOrdinal?.let { currentSections[it].sectionType },
                )
            }
    }
    var editingRows by rememberSaveable { mutableStateOf(false) }
    val openEditor = { editingRows = true }
    val customizeHome = stringResource(CommonR.string.home_customize_titleHome)
    val rowActions = rememberHomeRowActions(profileScopeId)
    if (editingRows) {
        HomeSectionsEditor(onDismiss = { editingRows = false }, activeProfile = activeProfile)
    }
    // Home can show the same item in several rows at once. Each poster placement
    // now carries a unique hero key (see MediaCard) so duplicates never collide
    // in the shared-transition layout — no per-screen claim registry needed.
    // iOS HomeView paints the shared SiloPageBackdrop; Home used to carry its
    // own, much brighter wash instead (a 10%-white core against iOS's 3.5%,
    // and a bottom edge that lightened where iOS darkens).
    val chromeHaze = rememberHazeState()
    Box(modifier = modifier.fillMaxSize()) {
        // The header's glass samples the feed, so it stays outside this Box.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .hazeSource(chromeHaze)
                .siloPageBackdrop(),
        ) {
            when {
                state.isLoading && emptyHome -> MediaRowsSkeleton(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(top = TabContentTop),
                )
                state.error != null && emptyHome -> ErrorView(
                    message = state.error?.text() ?: stringResource(CommonR.string.status_errorGeneric),
                    onRetry = { viewModel.loadSections() },
                )
                emptyHome && state.hasHiddenRows -> EmptyStateView(
                    title = stringResource(CommonR.string.home_hiddenSections),
                    subtitle = stringResource(CommonR.string.home_hiddenSectionsBody),
                    action = { CustomizeRowsButton(customizeHome, onClick = openEditor) },
                )
                emptyHome -> EmptyStateView(
                    title = stringResource(CommonR.string.home_empty),
                    subtitle = stringResource(CommonR.string.home_emptyBody),
                    action = { CustomizeRowsButton(customizeHome, onClick = openEditor) },
                )
                else -> PullToRefreshBox(
                    isRefreshing = state.isRefreshing,
                    onRefresh = { viewModel.refresh() },
                    // Background sits inside the source so the glass captures an
                    // opaque scene; a transparent capture composites the blur over
                    // the sharp content beneath instead of replacing it.
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Transparent),
                ) {
                    // Feed-scoped: unloaded images hold their thumbhash until the
                    // vertical fling settles (rows add their own horizontal gate).
                    DeferImagePresentationWhileScrolling(listState) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            item(key = "headerSpace") {
                                if (onLiveTvClick == null) {
                                    Spacer(Modifier.windowInsetsPadding(WindowInsets.statusBars).height(TabContentTop))
                                } else {
                                    HomeLiveTvEntry({ onLiveTvClick(null) }, Modifier.padding(bottom = TabContentGap))
                                }
                            }

                            @Composable
                            fun HomeSection(section: ResolvedSection) {
                                val opensUnifiedSeriesDetail =
                                    section.sectionType == "continue_watching" ||
                                        section.sectionType == "in_progress"
                                // A row filtered to one library opens its cards
                                // there, as that library's page does.
                                val libraryId = section.libraryIdInt
                                HomeSectionRow(
                                    section = section,
                                    onItemClick = { contentId ->
                                        val item = section.items.firstOrNull { it.contentId == contentId }
                                        val seriesId = item
                                            ?.takeIf { it.type.equals("episode", ignoreCase = true) }
                                            ?.seriesId
                                            ?.takeIf { it.isNotBlank() }
                                        // An episode page only redirects to its series
                                        // (seriesDetailRedirect), so open the series
                                        // directly. Outside Continue Watching this needs
                                        // the season number, which the redirect requires too.
                                        if (
                                            item != null && seriesId != null &&
                                            (opensUnifiedSeriesDetail || item.seasonNumber != null)
                                        ) {
                                            val knownParent = regularSections
                                                .asSequence()
                                                .flatMap { it.items.asSequence() }
                                                .firstOrNull { it.contentId == seriesId }
                                            val artwork = warmedSeriesArtwork[seriesId]
                                                ?: knownParent?.let {
                                                    WarmedSeriesArtwork(
                                                        url = it.backdropUrl ?: it.posterUrl,
                                                        thumbhash = it.backdropThumbhash
                                                            ?: it.posterThumbhash,
                                                    )
                                                }
                                                ?: item.seriesHeroBackdrop()?.let {
                                                    WarmedSeriesArtwork(url = it.url, thumbhash = it.thumbhash)
                                                }
                                            // MediaRow hands off the episode still, which
                                            // the series page never shows. Load with the
                                            // series artwork instead, or with none until
                                            // Home knows it, so the hero never swaps
                                            // one picture for another.
                                            heroHandoff?.pendingArtworkUrl = artwork?.url
                                            heroHandoff?.pendingArtworkThumbhash = artwork?.thumbhash
                                            // The series page reads this route cache-first,
                                            // which only Home's warm-up keeps fresh. For a
                                            // row it has not warmed, start those reads now
                                            // so the page joins them. A page opened in a
                                            // library skips the cache and these unscoped
                                            // reads, so warm nothing for it.
                                            val target = SeriesWarmTarget(seriesId, item.seasonNumber, item.contentId)
                                            if (
                                                libraryId == null &&
                                                (warmedSeriesArtwork[seriesId] == null || target !in seriesWarmTargets)
                                            ) {
                                                tapWarmupScope.startSeriesWarmup(catalogRepository, target)
                                            }
                                            onContinueWatchingItemClick(item, libraryId)
                                        } else if (opensUnifiedSeriesDetail && item != null) {
                                            onContinueWatchingItemClick(item, libraryId)
                                        } else {
                                            onItemClick(contentId, libraryId)
                                        }
                                    },
                                    onItemPlay = { item ->
                                        // Continue Watching can include audiobooks; the play
                                        // glyph must not drop them into the video player. Home
                                        // has no callback reaching Route.AudiobookPlayer (that
                                        // route needs a fileId SectionItem doesn't carry), so
                                        // send audiobooks to their detail page, which dispatches
                                        // audiobook playback correctly.
                                        if (isAudiobookItemType(item.type)) {
                                            onItemClick(item.contentId, libraryId)
                                        } else {
                                            onPlayClick(item.contentId, item.positionSeconds, libraryId)
                                        }
                                    },
                                    onSetWatched = viewModel::setWatched,
                                    onToggleFavorite = viewModel::toggleFavorite,
                                    onToggleWatchlist = viewModel::toggleWatchlist,
                                    onRemoveFromHome = viewModel::dismissFromHome,
                                    onExploreAllClick = onExploreSection?.let { open -> { open(section) } },
                                    onCollectionClick = onCollectionClick,
                                    activeProfileId = profileScopeId,
                                    titleActions = rowActions(section, openEditor),
                                    modifier = Modifier.padding(bottom = 24.dp),
                                )
                            }

                            fun liveRowsAfter(anchor: String?) {
                                if (onLiveTvClick == null) return
                                liveRows[anchor].orEmpty().forEach { live ->
                                    item(key = "tv-home-${live.row.id}", contentType = "tv-home") {
                                        Box(Modifier.padding(bottom = 24.dp)) {
                                            HomeOnNowRow(live, { onLiveChannelClick(live.row, it) }, { onLiveTvClick(live.row) })
                                        }
                                    }
                                }
                            }
                            liveRowsAfter(null)
                            if (regularSections.isEmpty() && state.error != null) {
                                item(key = "homeError") {
                                    ErrorView(
                                        message = state.error?.text() ?: stringResource(CommonR.string.status_errorGeneric),
                                        onRetry = { viewModel.loadSections() },
                                    )
                                }
                            }
                            regularSections.forEach { section ->
                                item(key = section.id, contentType = "section-row") {
                                    HomeSection(section)
                                }
                                liveRowsAfter(section.id)
                            }

                            item(key = "customize") {
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    CustomizeRowsButton(customizeHome, onClick = openEditor)
                                }
                            }

                            // iOS bottom padding = SiloTheme.largePadding (24), plus the
                            // translucent bottom chrome the content scrolls beneath.
                            item(key = "bottomPad") {
                                Spacer(modifier = Modifier.height(24.dp + LocalBottomChromeInset.current))
                            }
                        }
                    }
                }
            }

        }

        if (emptyHome && onLiveTvClick != null) HomeLiveTvEntry({ onLiveTvClick(null) })

        val scrimProgress by rememberTabHeaderScrim(listState)
        MainAppTopBar(
            hazeState = chromeHaze,
            scrimProgress = scrimProgress,
            activeProfile = activeProfile,
            onSearchClick = onSearchClick,
            remoteControl = remoteControl,
            onRequestsClick = onRequestsClick,
            onWatchPartyClick = onWatchPartyClick,
            onSettingsClick = onSettingsClick,
            onSignOutClick = onSignOutClick,
        )

    }
}

/** Opens Live TV from the top of Home, just under the pinned header. */
@Composable
private fun HomeLiveTvEntry(onClick: () -> Unit, modifier: Modifier = Modifier) {
    FilledTonalButton(
        onClick,
        modifier
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(start = TopBarEdgeMargin, top = TabContentTop - TabContentGap + TabHeaderPillGap),
    ) {
        Icon(Icons.Outlined.LiveTv, null, Modifier.size(20.dp))
        Spacer(Modifier.size(8.dp))
        Text(stringResource(CommonR.string.tv_title))
    }
}

/** The menu of a Home row's title. Its quick changes save straight away and say so when they fail. */
@Composable
private fun rememberHomeRowActions(profileId: String?): (ResolvedSection, () -> Unit) -> List<RowTitleAction> {
    val editor: HomeSectionsEditorViewModel = koinViewModel()
    val identities: IdentityTransitionBarrier = koinInject()
    val context = LocalContext.current
    val moveToTop = stringResource(CommonR.string.home_customize_moveToTop)
    val hideRow = stringResource(CommonR.string.home_customize_hideRow)
    val customize = stringResource(CommonR.string.home_customize_contextMenuAction)
    fun change(edit: (SectionPageEditor) -> Unit) {
        editor.quickEdit(
            profileId,
            identities.generation.value,
            onError = { Toast.makeText(context, it.text(context), Toast.LENGTH_LONG).show() },
            change = edit,
        )
    }
    return { section, openEditor ->
        buildList {
            // Home adds the separate Next Up row itself. It has no place in the saved layout.
            if (section.id != NEXT_UP_ROW_ID) {
                add(RowTitleAction(moveToTop, Icons.Default.VerticalAlignTop) {
                    change { page ->
                        val rows = page.state.value.rows
                        val from = rows.filterNot { it.hidden }.indexOfFirst { it.id == section.id }
                        page.setOrder(rows.map { it.id }, rows.moveVisibleRow(from, 0).map { it.id })
                    }
                })
                add(RowTitleAction(hideRow, Icons.Default.VisibilityOff) { change { it.setHidden(section.id, true) } })
            }
            add(RowTitleAction(customize, Icons.Default.Tune, openEditor))
        }
    }
}

/**
 * Starts [target]'s live reads ahead of navigation, so its series page joins
 * them instead of reading an older cached copy. Each read registers before
 * its first suspension unless another request holds the repository's lock,
 * and the repository keeps it running after the caller leaves composition.
 */
internal fun CoroutineScope.startSeriesWarmup(catalogRepository: CatalogRepository, target: SeriesWarmTarget) {
    launch(start = CoroutineStart.UNDISPATCHED) { catalogRepository.warmItemDetail(target.seriesId) }
    launch(start = CoroutineStart.UNDISPATCHED) { catalogRepository.warmSeasons(target.seriesId) }
    target.seasonNumber?.let { seasonNumber ->
        launch(start = CoroutineStart.UNDISPATCHED) { catalogRepository.warmEpisodes(target.seriesId, seasonNumber) }
    }
    launch(start = CoroutineStart.UNDISPATCHED) { catalogRepository.warmItemDetail(target.episodeContentId) }
}

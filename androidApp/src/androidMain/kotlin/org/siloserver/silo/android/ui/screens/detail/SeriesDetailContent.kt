package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.android.ui.navigation.rememberDetailListState
import org.siloserver.silo.android.ui.metadata.*
import org.siloserver.silo.android.ui.screens.collections.rememberCollectionPicker
import org.siloserver.silo.common.episodegaps.rememberEpisodeGapsController
import org.siloserver.silo.common.episodegaps.rememberSeasonPicker
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.localizedResources
import android.content.res.Resources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.android.ui.components.MediaActionRow
import org.siloserver.silo.android.ui.components.WatchedActionRow
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.theme.SiloBackground
import org.siloserver.silo.android.ui.util.rememberDominantColor
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs
import org.siloserver.silo.common.i18n.displayLowercaseFirst
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.hasMachineTranslatedOverview
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.ItemExtra
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonPicker
import org.siloserver.silo.model.catalog.trailerRailEntries
import org.siloserver.silo.model.settings.EpisodeSpoilers
import org.siloserver.silo.model.catalog.isEpisodeDescriptionTranslating
import org.siloserver.silo.common.episodegaps.rememberEpisodeGapRail
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalDensity
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling

/**
 * Phone series detail. Cinematic backdrop hero up top, then a scrollable
 * body of season chips + episode list, cast, and the details list.
 */
@Composable
fun SeriesDetailContent(
    detail: ItemDetail,
    similarItems: List<org.siloserver.silo.model.catalog.BrowseItem> = emptyList(),
    /** The collections row; null shows none. */
    collectionsRow: org.siloserver.silo.viewmodel.ItemCollectionsRow? = null,
    onCollectionClick: (org.siloserver.silo.model.section.SectionCollectionCard) -> Unit = {},
    onCollectionItemClick: (org.siloserver.silo.model.catalog.BrowseItem) -> Unit = {},
    seasons: List<Season>,
    selectedSeasonNumber: Int,
    episodes: List<EpisodeListItem>,
    episodesBySeason: Map<Int, List<EpisodeListItem>>,
    isLoadingEpisodes: Boolean,
    isFavorite: Boolean,
    isInWatchlist: Boolean,
    nextEpisodeLabel: String?,
    selectedEpisodeContentId: String?,
    selectedEpisodeDetail: ItemDetail?,
    isLoadingSelectedEpisodeDetail: Boolean,
    selectedVersionIndex: Int,
    isAutoVersion: Boolean,
    preferredQuality: String?,
    selectedAudioIndex: Int?,
    selectedSubtitleIndex: Int?,
    onVersionSelected: (Int?) -> Unit,
    onEditionSelected: (String) -> Unit,
    onAudioSelected: (Int?) -> Unit,
    onSubtitleSelected: (Int?) -> Unit,
    onPlayClick: () -> Unit,
    onPlayFromBeginning: (() -> Unit)? = null,
    resumeStoppedAtLabel: String? = null,
    primaryProgress: Float?,
    onEpisodePlayClick: (String, Double?) -> Unit,
    onEpisodeDetailClick: (String) -> Unit,
    onEpisodeWatchedChange: (String, Boolean) -> Unit,
    onSeasonSelected: (Int) -> Unit,
    /** A season the library has none of was picked; it has no episodes to read. */
    onUnavailableSeasonSelected: (Int) -> Unit = onSeasonSelected,
    /** The page's list of such seasons has answered: their numbers, to drop a selection it no longer lists. */
    onUnavailableSeasonsSettled: (Set<Int>) -> Unit = {},
    onSeasonWatchedChange: ((Season, Boolean) -> Unit)? = null,
    // Shuffle the whole series, or the season on screen; null where the
    // server doesn't offer that scope.
    onShuffleSeries: (() -> Unit)? = null,
    onShuffleSeason: ((Season) -> Unit)? = null,
    onFavoriteClick: () -> Unit,
    onWatchlistClick: () -> Unit,
    /** Marks every episode of the series; the hero's Watched button marks the shown episode. */
    onToggleSeriesWatched: () -> Unit,
    onPersonClick: (String) -> Unit,
    onSimilarItemClick: (String) -> Unit,
    onPlayExtra: (ItemExtra) -> Unit = {},
    onSeriesDownloadClick: (() -> Unit)? = null,
    onEpisodeDownloadClick: (() -> Unit)? = null,
    episodeDownloadState: DetailDownloadState = DetailDownloadState(),
    /** Series-level roll-up across ALL seasons: isDownloaded when every episode
     *  is downloaded, progress = downloaded/total fraction while partial. */
    seriesDownloadState: DetailDownloadState = DetailDownloadState(),
    /** The Watch Party overflow action (host, add, or suggest), when one applies. */
    partyAction: org.siloserver.silo.android.ui.screens.watchparty.DetailPartyAction? = null,
    trailerFetch: TrailerFetchState = TrailerFetchState.Hidden,
    onFindTrailers: () -> Unit = {},
    onCollectionsChanged: () -> Unit = {},
    translation: (@Composable () -> Unit)? = null,
    // The season whose translation job, which fills its episodes' descriptions, is running.
    translatingSeasonContentId: String? = null,
    /** The library the page was opened from; picks the series' presentation for its gaps. */
    libraryId: Int? = null,
    modifier: Modifier = Modifier,
) {
    val dominantColor by rememberDominantColor(
        imageUrl = detail.backdropUrl,
        fallback = SiloBackground,
        thumbhash = detail.backdropThumbhash,
    )
    val addToCollection = rememberCollectionPicker(detail.contentId, detail.title, onCollectionsChanged)
    var showAudioPicker by remember { mutableStateOf(false) }
    var showSubtitlePicker by remember { mutableStateOf(false) }

    val sourceTokens = HeroMetadata.seriesSourceTokens(detail)
    val factsLine = HeroMetadata.seriesFactsLine(detail, seasons)

    // The season picker also lists the seasons the library has none of;
    // selecting one shows its episodes as gap cards.
    val gapsController = rememberEpisodeGapsController(detail.contentId, libraryId)
    LaunchedEffect(gapsController, detail.contentId) { gapsController.loadSeasons(detail.contentId) }
    val gapsState = gapsController.state.collectAsState().value
    // Back from another page, this read may no longer list the season still
    // selected: once it answers, such a selection returns to the opening season.
    LaunchedEffect(gapsState.unavailableSeasonsSettled, gapsState.unavailableSeasons, seasons, selectedSeasonNumber) {
        if (gapsState.unavailableSeasonsSettled && seasons.isNotEmpty()) {
            onUnavailableSeasonsSettled(SeasonPicker.listedSeasonNumbers(gapsState.unavailableSeasons))
        }
    }
    val seasonPicker = rememberSeasonPicker(seasons, gapsState.unavailableSeasons, resetKey = detail.contentId)
    val selectedUnavailableSeason = seasonPicker.season(selectedSeasonNumber)
    // Such a season's rail is its gap cards alone: it loads until they answer,
    // and back from another page until the list read again answers.
    val awaitsUnavailableSeasonGaps = selectedUnavailableSeason?.let { !gapsState.gapsAnswered(it.contentId) } == true ||
        (!gapsState.unavailableSeasonsSettled && SeasonPicker.selectsUnavailableSeason(seasons, selectedSeasonNumber))
    val selectedSeason = selectedUnavailableSeason ?: seasons.firstOrNull { it.seasonNumber == selectedSeasonNumber }
    // Nothing to play while a season the library has none of is selected:
    // decided from the library seasons, since the unavailable list is read
    // again on return from another page. Watch Party plays the episode Play
    // would, so it drops out with Play, as on TV.
    val offersPlay = !SeasonPicker.selectsUnavailableSeason(seasons, selectedSeasonNumber)
    val seasonPartyAction = partyAction.takeIf { offersPlay }
    val gapRail = rememberEpisodeGapRail(
        series = detail,
        season = selectedSeason,
        episodes = episodes,
        episodesLoading = isLoadingEpisodes,
        libraryId = libraryId,
        controller = gapsController,
    )
    // An episode folded into another row's video (opened from search or an
    // old link) is no rail row; its page shows it from that row's video.
    val foldedAnchor = EpisodeRange.anchorOf(episodes, selectedEpisodeContentId)
    val selectedEpisode = EpisodeRange.rowFor(episodes, selectedEpisodeContentId)
    val loadedSelectedEpisodeDetail = selectedEpisodeDetail
        ?.takeIf { it.contentId == selectedEpisodeContentId }
    val usesEpisodeEditorial = selectedEpisode != null || selectedEpisodeContentId != null
    // Spoiler protection: the rail row's watch state is the one the long-press
    // "Mark as Watched" updates, so it wins over the loaded episode detail.
    val selectedEpisodeUnwatched = EpisodeSpoilers.isUnwatched(
        selectedEpisode?.userData ?: loadedSelectedEpisodeDetail?.userData,
    )
    val hidesSelectedEpisodeOverview =
        LocalEpisodeSpoilerPrefs.current.hidesOverview(selectedEpisodeUnwatched)
    val selectedEpisodeOverview = if (hidesSelectedEpisodeOverview) {
        null
    } else {
        loadedSelectedEpisodeDetail?.overview
            ?.takeIf { it.isNotBlank() }
            ?: selectedEpisode?.overview?.takeIf { it.isNotBlank() }
    }
    // A video holding several episodes is listed as its first one (the
    // anchor). Its page offers a tab per episode when their descriptions
    // differ; spoiler protection hides the description, so the tabs too.
    val rangeAnchorId = selectedEpisode?.takeIf(EpisodeRange::isMultiEpisode)?.contentId
    var selectedPartIndex by remember(rangeAnchorId) { mutableStateOf(0) }
    val partTabs = EpisodeRange.partTabs(selectedEpisode, hidesSelectedEpisodeOverview, selectedPartIndex)
    val shownPartIndex = partTabs?.selectedIndex ?: 0
    val shownEpisodeOverview = if (partTabs != null) partTabs.overview(selectedEpisodeOverview) else selectedEpisodeOverview
    // On a phone the hero sits above the episode carousel, so while a season
    // has a tabbed row every shown description keeps the tabs' space, as the
    // overview keeps its three lines.
    val spoilerPrefs = LocalEpisodeSpoilerPrefs.current
    val reservesPartTabsSpace = partTabs == null && !hidesSelectedEpisodeOverview && usesEpisodeEditorial &&
        episodes.any { row ->
            EpisodeRange.partTabs(row, spoilerPrefs.hidesOverview(EpisodeSpoilers.isUnwatched(row.userData)), 0) != null
        }
    val partTabsSlot: (@Composable () -> Unit)? = when {
        partTabs != null -> {
            {
                EpisodePartTabs(
                    parts = partTabs.parts,
                    selectedIndex = partTabs.selectedIndex,
                    onSelect = { selectedPartIndex = it },
                )
            }
        }
        reservesPartTabsSpace -> {
            { EpisodePartTabsSpace() }
        }
        else -> null
    }
    // Mark the episode overview by the same source the text above came from.
    val selectedEpisodeOverviewMachineTranslated = when {
        !loadedSelectedEpisodeDetail?.overview.isNullOrBlank() ->
            hasMachineTranslatedOverview(loadedSelectedEpisodeDetail?.machineTranslatedFields)
        selectedEpisodeOverview != null -> hasMachineTranslatedOverview(selectedEpisode?.machineTranslatedFields)
        else -> false
    }
    // The loaded detail tracks the rail's pending language, and wins once loaded.
    val selectedEpisodePendingLanguage = if (loadedSelectedEpisodeDetail != null) {
        loadedSelectedEpisodeDetail.pendingTranslationLanguage
    } else {
        selectedEpisode?.pendingTranslationLanguage
    }
    val selectedEpisodeTranslating = isEpisodeDescriptionTranslating(
        pendingLanguage = selectedEpisodePendingLanguage,
        shownSeasonContentId = selectedSeason?.contentId,
        translatingContentId = translatingSeasonContentId,
    )
    val shownEpisodeMachineTranslated =
        partTabs?.isMachineTranslated(selectedEpisodeOverviewMachineTranslated)
            ?: selectedEpisodeOverviewMachineTranslated
    val episodeTranslationLabel: (@Composable () -> Unit)? = when {
        hidesSelectedEpisodeOverview -> null
        shownPartIndex == 0 && selectedEpisodeTranslating -> {
            { TranslatingDescriptionLabel() }
        }
        shownEpisodeMachineTranslated -> {
            { DetailMachineTranslatedLabel() }
        }
        else -> null
    }
    // iOS keeps the series cast credit stable while the selected episode's
    // overview and playback options change. Reusing the series credit avoids
    // replacing it with a skeleton (and repainting different names) on every
    // horizontal episode selection.
    val resources = localizedResources()
    val seriesCastNames = remember(detail.contentId, detail.cast) {
        detail.cast.take(3).map { it.name }.takeIf { it.isNotEmpty() }?.joinToString(separator = ", ")
    }
    val fixedSeriesCredit = seriesCastNames?.let { stringResourceWithNames(CommonR.string.detail_starring, it) }
    val markableSelectedSeason = selectedSeason?.takeIf {
        onSeasonWatchedChange != null && it.episodeCount > 0
    }
    // Hidden on a season with fewer than two playable episodes.
    val shuffleableSelectedSeason = selectedSeason?.takeIf {
        onShuffleSeason != null && org.siloserver.silo.model.shuffle.canShuffleSeason(episodes)
    }
    val episodeCountSubtitle = selectedSeason?.episodeCount?.takeIf { it > 0 }?.let { count ->
        pluralStringResource(CommonR.plurals.detail_episodeCount, count, count, LocaleFormat.integer(count))
    }

    val playbackSelector: @Composable () -> Unit = {
        if (selectedEpisodeContentId != null) {
            when {
                isLoadingSelectedEpisodeDetail || loadedSelectedEpisodeDetail == null ->
                    PlaybackSelectorSkeleton()
                else -> {
                    val selectedVersion = loadedSelectedEpisodeDetail.versions.getOrNull(selectedVersionIndex)
                    val audioTracks = selectedVersion?.audioTracks.orEmpty()
                    val subtitleTracks = selectedVersion?.subtitleTracks.orEmpty()
                    PlaybackSelectorCard {
                        EditionVersionSelectorRows(
                            detail = loadedSelectedEpisodeDetail,
                            selectedVersionIndex = selectedVersionIndex,
                            isAutoVersion = isAutoVersion,
                            preferredQuality = preferredQuality,
                            onVersionSelected = onVersionSelected,
                            onEditionSelected = onEditionSelected,
                        )
                        PlaybackSelectorDivider()
                        TrackSelectorRow(
                            icon = Icons.Outlined.AudioFile,
                            label = stringResource(CommonR.string.detail_audio),
                            value = if (audioTracks.isEmpty()) {
                                stringResource(CommonR.string.detail_trackUnavailable)
                            } else formatAudioValueLabel(
                                resources,
                                audioTracks,
                                selectedAudioIndex,
                                selectedVersion?.effectiveAudioTrackIndex,
                            ),
                            onClick = { showAudioPicker = true },
                            interactive = audioTracks.size > 1,
                        )
                        PlaybackSelectorDivider()
                        TrackSelectorRow(
                            icon = Icons.Outlined.ClosedCaption,
                            label = stringResource(CommonR.string.detail_subtitles),
                            value = if (subtitleTracks.isEmpty()) {
                                stringResource(CommonR.string.detail_trackUnavailable)
                            } else formatSubtitleValueLabel(
                                resources,
                                subtitleTracks,
                                selectedSubtitleIndex,
                                seriesSignature = loadedSelectedEpisodeDetail.effectiveSubtitleTrackSignature,
                                seriesOff = loadedSelectedEpisodeDetail.effectiveSubtitleTrackSignature == null &&
                                    loadedSelectedEpisodeDetail.effectiveSubtitleMode.equals("off", ignoreCase = true),
                            ),
                            onClick = { showSubtitlePicker = true },
                            interactive = subtitleTracks.size > 1,
                        )
                    }
                }
            }
        }
    }

    val feedState = rememberDetailListState()
    // A picked season can change the hero's height (one with nothing to play
    // has no Play or version card): the season row stays where it was tapped,
    // whether it is its own feed item or, on a wide screen, inside the hero.
    val heldFeedPosition = rememberHeldListPosition(feedState)
    val episodeSection: @Composable (Boolean) -> Unit = { showsEpisodeDetails ->
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (seasons.isNotEmpty()) {
                SeasonChips(
                    seasons = seasons,
                    selectedSeasonNumber = selectedSeasonNumber,
                    modifier = Modifier.holdAnchor(heldFeedPosition),
                    onSeasonSelected = { number ->
                        heldFeedPosition.hold(if (showsEpisodeDetails) HeroFeedItemKey else EpisodesFeedItemKey)
                        if (seasonPicker.season(number) != null) onUnavailableSeasonSelected(number) else onSeasonSelected(number)
                    },
                    onSeasonWatchedChange = onSeasonWatchedChange,
                    picker = seasonPicker,
                )
            }
            if (showsEpisodeDetails) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    SectionHeader(
                        title = seriesSeasonSectionTitle(resources, selectedSeason),
                        trailingText = episodeCountSubtitle,
                    )
                    Text(
                        text = stringResource(CommonR.string.detail_tapToFocus),
                        fontSize = 11.sp,
                        color = DetailTertiaryText,
                        modifier = Modifier.padding(horizontal = SafePadding),
                    )
                }
            } else {
                SectionHeader(
                    title = seriesSeasonSectionTitle(resources, selectedSeason),
                    trailingText = episodeCountSubtitle,
                )
            }
            androidx.compose.runtime.CompositionLocalProvider(LocalPart provides partTabs?.selected) {
                SeasonEpisodePager(
                    seasons = seasons,
                    selectedSeasonNumber = selectedSeasonNumber,
                    episodes = episodes,
                    episodesBySeason = episodesBySeason,
                    isLoadingEpisodes = isLoadingEpisodes || awaitsUnavailableSeasonGaps,
                    onSeasonSelected = onSeasonSelected,
                    onEpisodePlayClick = onEpisodePlayClick,
                    onEpisodeDetailClick = onEpisodeDetailClick,
                    onEpisodeWatchedChange = onEpisodeWatchedChange,
                    // A folded episode has no card; its row is the current one.
                    highlightContentId = foldedAnchor?.contentId ?: selectedEpisodeContentId,
                    showsSeasonSelector = false,
                    selectsCenteredEpisode = !showsEpisodeDetails,
                    allowsSeasonPaging = false,
                    tapToFocusEpisode = showsEpisodeDetails,
                    episodeLabels = detail.episodeLabels,
                    gapRail = gapRail,
                )
            }
        }
    }

    // Feed the pinned header. Only the first item (the hero) matters: it is
    // taller than the fade range, so once it has scrolled away the header is
    // already fully settled.
    val detailScroll = LocalDetailScrollState.current
    if (detailScroll != null) {
        val density = LocalDensity.current
        LaunchedEffect(feedState, detailScroll, density) {
            snapshotFlow {
                if (feedState.firstVisibleItemIndex > 0) {
                    HeaderSettledDp
                } else {
                    with(density) { feedState.firstVisibleItemScrollOffset.toDp().value }
                }
            }.collect { detailScroll.update(it) }
        }
    }
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
    val isExpandedDetailLayout = maxWidth >= ExpandedDetailBreakpoint
    DetailPageSurface(
        backdropUrl = detail.backdropUrl,
        backdropThumbhash = detail.backdropThumbhash,
        tint = dominantColor,
    ) {
    DeferImagePresentationWhileScrolling(feedState) {
    // iOS below-fold section spacing is 36 (hero→first section 32). Use 36
    // uniformly — the closest single-value match to the iOS column rhythm.
    LazyColumn(
        state = feedState,
        modifier = Modifier
            .fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(36.dp),
    ) {
        item(key = HeroFeedItemKey, contentType = "detail-hero") {
            AdaptiveDetailHero(
                detail = detail,
                eyebrow = null,
                sourceTokens = sourceTokens,
                factsLine = factsLine,
                dominantColor = dominantColor,
                overviewText = if (isExpandedDetailLayout) {
                    detail.overview
                } else if (usesEpisodeEditorial) {
                    shownEpisodeOverview
                } else {
                    detail.overview
                },
                // A hidden (spoiler) overview collapses instead of leaving
                // the reserved block empty between the actions and the credit.
                reserveOverviewSpace = !isExpandedDetailLayout && usesEpisodeEditorial &&
                    !hidesSelectedEpisodeOverview,
                directorText = fixedSeriesCredit,
                isCreditLoading = false,
                reserveCreditSpace = !isExpandedDetailLayout && usesEpisodeEditorial,
                translation = if (isExpandedDetailLayout || !usesEpisodeEditorial) translation else episodeTranslationLabel,
                belowOverview = if (isExpandedDetailLayout) null else playbackSelector,
                belowTitle = foldedAnchor?.let { anchor ->
                    { EpisodePartOfLink(anchor = anchor, onClick = { onEpisodeDetailClick(anchor.contentId) }) }
                },
                aboveOverview = partTabsSlot,
                expandedBelowOverview = {
                    episodeSection(true)
                    playbackSelector()
                },
            ) {
                // A folded episode has no watch state of its own: its video's row is marked, as in the rail.
                val markedRow = foldedAnchor ?: selectedEpisode
                val episodeWatched = markedRow?.userData?.played == true
                HeroActionStack(
                    primaryLabel = computePlayLabel(
                        resources,
                        detail,
                        nextEpisodeLabel = selectedEpisode?.let {
                            episodeNumberText(resources, it, detail.episodeLabels)
                        } ?: nextEpisodeLabel,
                        resumes = onPlayFromBeginning != null,
                    ),
                    // A season the library has none of has nothing to play,
                    // and Play must not fall back to the series.
                    onPlay = onPlayClick.takeIf { offersPlay },
                    onPlayFromBeginning = onPlayFromBeginning.takeIf { offersPlay },
                    resumeStoppedAtLabel = resumeStoppedAtLabel,
                    primaryProgress = primaryProgress,
                    isFavorite = isFavorite,
                    isInWatchlist = isInWatchlist,
                    isWatched = episodeWatched,
                    onToggleFavorite = onFavoriteClick,
                    onToggleWatchlist = onWatchlistClick,
                    onToggleWatched = {
                        markedRow?.let { onEpisodeWatchedChange(it.contentId, !episodeWatched) }
                    },
                    watchedLabels = HeroToggleLabels(
                        caption = stringResource(CommonR.string.detail_watched),
                        turnOn = stringResource(CommonR.string.detail_more_markEpisodeWatched),
                        turnOff = stringResource(CommonR.string.detail_more_markEpisodeUnwatched),
                    ),
                    watchedEnabled = markedRow != null,
                    overflow = { dismiss ->
                        val part = partTabs?.selected
                        val episodeId = part?.contentId ?: selectedEpisodeContentId
                        val children = listOfNotNull(
                            // Only a library season has metadata to manage.
                            selectedSeason?.takeIf { selectedUnavailableSeason == null }
                                ?.let { MetadataTarget(it.contentId, "season", phoneSeasonLabel(resources, it), series = detail.contentId) },
                            episodeId?.let {
                                val number = part?.episodeNumber ?: selectedEpisode?.episodeNumber ?: loadedSelectedEpisodeDetail?.episodeNumber
                                val code = number?.let { n -> episodeCode(resources, selectedSeasonNumber, n) }
                                val title = part?.title ?: selectedEpisode?.title ?: loadedSelectedEpisodeDetail?.title
                                MetadataTarget(it, "episode", listOfNotNull(code, title).joinToString(" · "), series = detail.contentId)
                            },
                        )
                        if (onShuffleSeries != null) {
                            MediaActionRow(
                                text = stringResource(CommonR.string.detail_more_shuffleSeries),
                                icon = Icons.Filled.Shuffle,
                                accent = SiloAccent.Blue,
                                onClick = {
                                    dismiss()
                                    onShuffleSeries()
                                },
                            )
                        }
                        if (shuffleableSelectedSeason != null && onShuffleSeason != null) {
                            MediaActionRow(
                                text = stringResource(
                                    CommonR.string.detail_more_shuffleSeason,
                                    phoneSeasonLabel(resources, shuffleableSelectedSeason),
                                ),
                                icon = Icons.Filled.Shuffle,
                                accent = SiloAccent.Blue,
                                onClick = {
                                    dismiss()
                                    onShuffleSeason(shuffleableSelectedSeason)
                                },
                            )
                        }
                        if (markableSelectedSeason != null && onSeasonWatchedChange != null) {
                            val seasonWatched = markableSelectedSeason.userData?.played == true
                            WatchedActionRow(
                                text = stringResourceWithNames(
                                    if (seasonWatched) {
                                        CommonR.string.detail_more_markNamedSeasonUnwatched
                                    } else {
                                        CommonR.string.detail_more_markNamedSeasonWatched
                                    },
                                    phoneSeasonLabel(resources, markableSelectedSeason),
                                ),
                                isWatched = seasonWatched,
                                onClick = {
                                    dismiss()
                                    onSeasonWatchedChange(markableSelectedSeason, !seasonWatched)
                                },
                            )
                        }
                        val seriesWatched = detail.userData?.played == true
                        WatchedActionRow(
                            text = stringResource(
                                if (seriesWatched) {
                                    CommonR.string.detail_more_markSeriesUnwatched
                                } else {
                                    CommonR.string.detail_more_markSeriesWatched
                                },
                            ),
                            isWatched = seriesWatched,
                            onClick = {
                                dismiss()
                                onToggleSeriesWatched()
                            },
                        )
                        if (seasonPartyAction != null) DetailPartyActionRow(seasonPartyAction, dismiss)
                        TitleMenuActions(detail, addToCollection, trailerFetch, onFindTrailers, dismiss)
                        ManageRow(MetadataTarget(detail.contentId, "series", detail.title), children, dismiss)
                    },
                    downloadSlot = if (onSeriesDownloadClick != null || onEpisodeDownloadClick != null) {
                        {
                            var showDownloadMenu by remember { mutableStateOf(false) }
                            val downloadState = if (onEpisodeDownloadClick != null) {
                                episodeDownloadState
                            } else {
                                seriesDownloadState
                            }
                            Box {
                                DownloadCircleButton(
                                    isDownloaded = downloadState.isDownloaded,
                                    progress = downloadState.progress,
                                    // A selected episode must never fall back to
                                    // downloading the whole series while it loads.
                                    enabled = selectedEpisodeContentId == null || onEpisodeDownloadClick != null,
                                    onClick = {
                                        if (onEpisodeDownloadClick != null && onSeriesDownloadClick != null) {
                                            showDownloadMenu = true
                                        } else {
                                            (onEpisodeDownloadClick ?: onSeriesDownloadClick)?.invoke()
                                        }
                                    },
                                )
                                SiloDropdownMenu(
                                    expanded = showDownloadMenu,
                                    onDismissRequest = { showDownloadMenu = false },
                                ) {
                                    if (onEpisodeDownloadClick != null) {
                                        SiloDropdownMenuItem(
                                            text = { Text(stringResource(when {
                                                episodeDownloadState.isDownloaded -> CommonR.string.detail_episodeDownloaded
                                                episodeDownloadState.progress != null -> CommonR.string.detail_cancelEpisodeDownload
                                                else -> CommonR.string.detail_downloadEpisode
                                            })) },
                                            enabled = !episodeDownloadState.isDownloaded,
                                            onClick = {
                                                showDownloadMenu = false
                                                onEpisodeDownloadClick()
                                            },
                                        )
                                    }
                                    if (onSeriesDownloadClick != null) {
                                        SiloDropdownMenuItem(
                                            text = {
                                                Text(
                                                    stringResource(
                                                        if (seriesDownloadState.isDownloaded) {
                                                            CommonR.string.detail_seriesDownloaded
                                                        } else {
                                                            CommonR.string.detail_downloadSeries
                                                        },
                                                    ),
                                                )
                                            },
                                            enabled = !seriesDownloadState.isDownloaded,
                                            onClick = {
                                                showDownloadMenu = false
                                                onSeriesDownloadClick()
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        null
                    },
                )
                TrailerFetchStatusPill(trailerFetch)
            }
        }

        if (!isExpandedDetailLayout) {
            item(key = EpisodesFeedItemKey, contentType = "detail-episodes") {
                episodeSection(false)
            }
        }

        if (detail.cast.isNotEmpty()) {
            item(contentType = "detail-cast") {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    SectionHeader(title = stringResource(CommonR.string.detail_cast))
                    CastCrewSection(
                        cast = detail.cast,
                        onPersonClick = onPersonClick,
                    )
                }
            }
        }

        // The collections holding the series, below Cast & Crew (web).
        if (collectionsRow != null) {
            item(contentType = "detail-collections") {
                ItemCollectionsRail(
                    row = collectionsRow,
                    onCollectionClick = onCollectionClick,
                    onItemClick = onCollectionItemClick,
                )
            }
        }

        val trailerEntries = trailerRailEntries(detail)
        if (trailerEntries.isNotEmpty()) {
            item(contentType = "detail-trailers") {
                TrailersRail(entries = trailerEntries, onPlayExtra = onPlayExtra)
            }
        }

        item(contentType = "detail-facts") {
            // Header renders inside DetailFactsList, gated on having facts.
            DetailFactsList(detail = detail)
        }

        item(contentType = "detail-similar") {
            SimilarRail(
                items = similarItems,
                onSelect = onSimilarItemClick,
            )
        }

        item(contentType = "detail-spacer") {
            Spacer(modifier = Modifier.height(40.dp))
        }
    }
    }
    }

    loadedSelectedEpisodeDetail?.let { episodeDetail ->
        val version = episodeDetail.versions.getOrNull(selectedVersionIndex)
        if (showAudioPicker) {
            AudioPickerSheet(
                tracks = version?.audioTracks.orEmpty(),
                selectedIndex = selectedAudioIndex,
                onSelect = { onAudioSelected(it); showAudioPicker = false },
                onDismiss = { showAudioPicker = false },
            )
        }
        if (showSubtitlePicker) {
            SubtitlePickerSheet(
                tracks = version?.subtitleTracks.orEmpty(),
                selectedIndex = selectedSubtitleIndex,
                onSelect = { onSubtitleSelected(it); showSubtitlePicker = false },
                onDismiss = { showSubtitlePicker = false },
            )
        }
    }
    }
}

internal fun seriesSeasonSectionTitle(resources: Resources, season: Season?): String =
    season?.let { resources.getString(CommonR.string.detail_seasonEpisodes, phoneSeasonLabel(resources, it)) }
        ?: resources.getString(CommonR.string.detail_episodes_title)

// Retained for formatter tests and non-visual accessibility copy even though
// the iOS-aligned Episodes header no longer renders a season download button.
internal fun seriesSeasonSectionLabel(resources: Resources, season: Season?): String =
    season?.let { phoneSeasonLabel(resources, it) } ?: resources.getString(CommonR.string.detail_episodes_title)

internal fun seasonDownloadContentDescription(
    resources: Resources,
    season: Season,
    isDownloaded: Boolean,
): String {
    val label = phoneSeasonLabel(resources, season)
    return if (isDownloaded) {
        resources.getString(CommonR.string.detail_seasonDownloaded, label)
    } else {
        resources.getString(CommonR.string.detail_downloadSeason, label.displayLowercaseFirst())
    }
}

private const val HeroFeedItemKey = "detail-hero"
private const val EpisodesFeedItemKey = "detail-episodes"
